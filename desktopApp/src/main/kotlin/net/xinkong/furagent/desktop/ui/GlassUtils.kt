package net.xinkong.furagent.desktop.ui

import net.xinkong.furagent.desktop.system.DesktopLogger

/**
 * Glass 相关的非 Composable 工具。
 *
 * 拆分 从 Glass.kt 抽出（原文件 1480 行，职责过杂）。
 * 这里只放纯 JVM 工具 / 格式化函数，不依赖任何 Composable。
 */

// 下载速度 / 剩余时间格式化

internal fun formatSpeed(bps: Long): String = when {
    bps <= 0 -> "-"
    bps < 1024 -> "${bps}B/s"
    bps < 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fKB/s", bps / 1024.0)
    else -> String.format(java.util.Locale.US, "%.1fMB/s", bps / 1024.0 / 1024.0)
}

internal fun formatEta(sec: Long): String = when {
    sec < 0 -> "-"
    sec < 60 -> "${sec}秒"
    sec < 3600 -> "${sec / 60}分${sec % 60}秒"
    else -> "${sec / 3600}小时${(sec % 3600) / 60}分"
}

// 安全剪贴板

object SafeClipboard {
    fun setText(text: String): Boolean {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            try {
                val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                cb.setContents(java.awt.datatransfer.StringSelection(text), null)
                return true
            } catch (t: Throwable) {
                lastError = t
                if (attempt < 2) {
                    try { Thread.sleep(60) } catch (_: InterruptedException) { }
                }
            }
        }
        try {
            DesktopLogger.warn(
                "Clipboard",
                "复制到剪贴板失败（3 次重试后仍失败）：${lastError?.javaClass?.simpleName}: ${lastError?.message}"
            )
        } catch (_: Exception) { }
        return false
    }

    fun getText(): String? {
        repeat(3) { attempt ->
            try {
                val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                if (cb.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.stringFlavor)) {
                    return cb.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
                }
                return null
            } catch (_: Throwable) {
                if (attempt < 2) {
                    try { Thread.sleep(60) } catch (_: InterruptedException) { }
                }
            }
        }
        return null
    }

    /**
     * 读剪贴板里的文件列表（文件管理器里 Ctrl+C 一个文件后）。
     * 首选 javaFileListFlavor（Windows 资源管理器 / macOS Finder 都放这个），
     * 兜底 text/uri-list（GNOME/KDE 等 Linux 文件管理器）。
     * 返回文件的绝对路径；读不到返回空列表。
     */
    fun getFiles(): List<String> {
        repeat(3) { attempt ->
            try {
                val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                // 主路径：Java 标准文件列表 flavor
                val fileFlavor = java.awt.datatransfer.DataFlavor.javaFileListFlavor
                if (cb.isDataFlavorAvailable(fileFlavor)) {
                    val data = cb.getData(fileFlavor)
                    if (data is java.util.List<*>) {
                        val paths = data.mapNotNull { (it as? java.io.File)?.absolutePath }
                        if (paths.isNotEmpty()) return paths
                    }
                }
                // 兜底：URI 列表文本（部分 Linux 文件管理器）
                val uriFlavor = try {
                    java.awt.datatransfer.DataFlavor("text/uri-list; class=java.io.InputStream", "uri-list")
                } catch (_: Exception) { null }
                if (uriFlavor != null && cb.isDataFlavorAvailable(uriFlavor)) {
                    val stream = cb.getData(uriFlavor) as? java.io.InputStream
                    if (stream != null) {
                        val paths = stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            lines.map { it.trim() }
                                .filter { it.startsWith("file://", ignoreCase = true) }
                                .mapNotNull { runCatching { java.net.URI(it).path }.getOrNull() }
                                .filter { it.isNotBlank() }
                                .toList()
                        }
                        if (paths.isNotEmpty()) return paths
                    }
                }
                return emptyList()
            } catch (_: Throwable) {
                if (attempt < 2) {
                    try { Thread.sleep(60) } catch (_: InterruptedException) { }
                }
            }
        }
        return emptyList()
    }

    fun getImage(): java.awt.Image? {
        repeat(3) { attempt ->
            try {
                val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                if (cb.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.imageFlavor)) {
                    return cb.getData(java.awt.datatransfer.DataFlavor.imageFlavor) as? java.awt.Image
                }
                return null
            } catch (_: Throwable) {
                if (attempt < 2) {
                    try { Thread.sleep(60) } catch (_: InterruptedException) { }
                }
            }
        }
        return null
    }
}
