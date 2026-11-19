package net.xinkong.furagent.shared.tools

import java.io.File

/**
 * 文件树 / 递归体积汇总的纯逻辑工具（Android + Desktop 共用）。
 *
 * 背景：list_files 原本只列单层、目录体积显示为空、列目录分支还没应用 max_results，
 * 大目录会把 AI 上下文撑爆，AI 只能退回去写脚本 `du`。这里提供受保护的树遍历与体积汇总。
 *
 * 所有遍历都有【深度上限 + 节点上限 + 软链环去重】三重保护，避免超大目录 / 符号链接环
 * 把工具卡死。超限会在结果里标记 truncated，而不是静默截断或抛异常。
 */
object FileTree {

    data class SizeResult(
        val bytes: Long = 0L,
        val files: Int = 0,
        val dirs: Int = 0,
        val truncated: Boolean = false
    )

    data class Options(
        val maxDepth: Int = 4,
        val maxEntries: Int = 300,
        val includeFiles: Boolean = true,
        val showFileSize: Boolean = true
    )

    /**
     * 递归汇总目录体积。
     *
     * @param maxDepth 相对起始目录的最大递归深度
     * @param maxNodes 最多访问多少节点，超过即停止并标记 truncated
     */
    fun directorySize(dir: File, maxDepth: Int = 20, maxNodes: Int = 20000): SizeResult {
        if (!dir.exists() || !dir.isDirectory) return SizeResult()
        var bytes = 0L
        var files = 0
        var dirs = 0
        var truncated = false
        val visited = HashSet<String>()

        fun walk(f: File, depth: Int) {
            if (truncated) return
            val canon = try { f.canonicalPath } catch (_: Exception) { f.absolutePath }
            if (!visited.add(canon)) return
            if (visited.size > maxNodes) { truncated = true; return }
            if (f.isFile) {
                bytes += f.length()
                files++
                return
            }
            if (!f.isDirectory) return
            if (depth >= maxDepth) {
                // 深度到顶：把该目录自身当成一个待统计项，不再下钻，标记为截断。
                truncated = true
                return
            }
            dirs++
            val children = listChildren(f) ?: return
            for (c in children) walk(c, depth + 1)
        }

        walk(dir, 0)
        return SizeResult(bytes, files, dirs, truncated)
    }

    /** 渲染树形结构。formatSize 由宿主提供，复用 host.formatSize 保持口径一致。 */
    fun render(root: File, options: Options, formatSize: (Long) -> String): String {
        val sb = StringBuilder()
        sb.append(root.absolutePath).append('/')
        var entries = 0
        var truncated = false
        val visited = HashSet<String>()
        val maxDepth = options.maxDepth.coerceIn(1, 20)
        val maxEntries = options.maxEntries.coerceIn(1, 2000)

        fun line(f: File, depth: Int, prefix: String, isLast: Boolean) {
            if (truncated) return
            if (entries >= maxEntries) { truncated = true; return }
            val canon = try { f.canonicalPath } catch (_: Exception) { f.absolutePath }
            if (!visited.add(canon)) return
            val branch = if (isLast) "└─ " else "├─ "
            val sizeTxt = if (f.isFile && options.showFileSize) " (${formatSize(f.length())})" else ""
            sb.append('\n').append(prefix).append(branch).append(f.name)
                .append(if (f.isDirectory) "/" else "").append(sizeTxt)
            entries++
            if (!f.isDirectory || depth >= maxDepth) return
            val children = listChildren(f)
                ?.filter { options.includeFiles || it.isDirectory }
                .orEmpty()
            if (children.isEmpty()) return
            val childPrefix = prefix + if (isLast) "   " else "│  "
            for (i in children.indices) {
                line(children[i], depth + 1, childPrefix, i == children.lastIndex)
            }
        }

        val top = listChildren(root)
            ?.filter { options.includeFiles || it.isDirectory }
            .orEmpty()
        for (i in top.indices) line(top[i], 1, "", i == top.lastIndex)
        if (truncated) {
            sb.append("\n\n… 已截断：达到深度上限 ${maxDepth} 或条目上限 ${maxEntries}")
        }
        return sb.toString()
    }

    /** 稳定排序：目录在前，再按名字。避免 listFiles 返回顺序不确定。 */
    private fun listChildren(dir: File): List<File>? {
        return try {
            dir.listFiles()?.toList()
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        } catch (_: Exception) {
            null
        }
    }
}
