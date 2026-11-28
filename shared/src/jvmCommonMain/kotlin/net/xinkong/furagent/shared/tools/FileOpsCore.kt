package net.xinkong.furagent.shared.tools

import java.io.File

/**
 * file_op 的纯逻辑核心（create / rename / copy / edit）。
 *
 * Android 端有 FileTools.kt 自己实现，桌面端通过这里的共享核心接入，
 * 避免同样的"跨盘 rename 降级 / 目录递归复制 / 危险根校验"写两遍。
 *
 * 设计：
 *  - 只处理【已解析好的绝对路径】，路径解析/别名展开由各端 host 负责。
 *  - 确认由调用方注入 [confirm] 回调（返回 true 才继续），各端用自己的弹窗。
 *  - 删除走回收站：rename 跨盘降级时源不硬删，交给 [trash] 回调移入回收站。
 *  - 每个 op 返回人类可读的结果字符串，失败以"失败："开头（与各端工具约定一致）。
 */
object FileOpsCore {

    /** 危险路径校验结果：null 表示安全。 */
    fun guard(path: String): String? = BatchTargets.dangerousPathReason(path)

    /**
     * 创建文件。
     * @param content 文件内容
     */
    suspend fun create(path: String, content: String, confirm: suspend (String) -> Boolean): String {
        guard(path)?.let { return "失败：$it" }
        val f = File(path)
        if (f.exists()) return "失败：文件已存在，如需修改请用 edit"
        if (!confirm("AI 请求创建文件：\n$path\n\n内容预览：\n${preview(content)}\n\n是否允许？")) {
            return "User rejected the creation; file not created"
        }
        return try {
            f.parentFile?.mkdirs()
            f.writeText(content, Charsets.UTF_8)
            "已创建文件：$path（${content.length} 字符）"
        } catch (e: Exception) {
            "创建失败：${e.message}"
        }
    }

    /**
     * 覆盖写入已存在文件。
     */
    suspend fun edit(path: String, content: String, confirm: suspend (String) -> Boolean): String {
        guard(path)?.let { return "失败：$it" }
        val f = File(path)
        if (!f.exists()) return "失败：文件不存在 $path"
        if (f.isDirectory) return "失败：这是目录而非文件 $path"
        if (!confirm("AI 请求覆盖写入：\n$path\n\n新内容预览：\n${preview(content)}\n\n是否允许？")) {
            return "User rejected the edit; file unchanged"
        }
        return try {
            f.writeText(content, Charsets.UTF_8)
            "已更新文件：$path（${content.length} 字符）"
        } catch (e: Exception) {
            "编辑失败：${e.message}"
        }
    }

    /**
     * 重命名 / 移动（文件或目录）。
     * renameTo 跨文件系统会失败，此时退化为"复制 → 校验 → 源移入回收站"，
     * 保证不硬删源（与 TrashHelper 的安全原则一致）。
     *
     * @param trash 把源移入回收站的函数；返回 null 表示成功，非 null 是失败原因
     */
    suspend fun rename(
        oldPath: String,
        newPath: String,
        confirm: suspend (String) -> Boolean,
        trash: suspend (String) -> String?,
        overwrite: Boolean = false
    ): String {
        guard(oldPath)?.let { return "失败：$it" }
        guard(newPath)?.let { return "失败：$it" }
        val src = File(oldPath)
        val dst = File(newPath)
        if (!src.exists()) return "失败：源不存在 $oldPath"
        if (src.canonicalPath == dst.canonicalPath) return "失败：源和目标相同"
        if (dst.exists() && !overwrite) return "失败：目标已存在 $newPath（如需覆盖请传 overwrite=true）"
        if (!confirm("AI 请求重命名/移动：\n从：$oldPath\n到：$newPath\n\n是否允许？")) {
            return "User rejected the rename; file unchanged"
        }
        return try {
            dst.parentFile?.mkdirs()
            // 覆盖目标前先移入回收站，而不是硬删——否则后续 renameTo/复制失败
            // 会让目标永久丢失（回收站与备份都覆盖不到）。trash 失败则中止，保住目标。
            if (dst.exists() && overwrite) {
                val trashErr = trash(dst.absolutePath)
                if (trashErr != null) {
                    return "重命名失败：目标已存在且无法移入回收站（$trashErr），未覆盖。请手动处理后重试"
                }
            }
            if (src.renameTo(dst)) {
                "已重命名：$oldPath -> $newPath"
            } else {
                // 跨盘或权限导致 renameTo 失败，退化：复制 → 校验 → 源进回收站。
                // 必须看复制函数自身的返回值/完整性，不能只看 dst.exists()：
                // copyRecursively 部分失败时目录已存在，旧写法会误判成功并把源移入回收站，造成数据丢失。
                val copied = if (src.isDirectory) {
                    src.copyRecursively(dst, overwrite = true)
                } else {
                    src.copyTo(dst, overwrite = true); dst.exists() && dst.length() == src.length()
                }
                if (!copied) return "重命名失败：复制未通过校验，源文件未动"
                val trashErr = trash(oldPath)
                if (trashErr != null) {
                    return "重命名失败：目标已复制到 $newPath，但源移入回收站失败（$trashErr），请手动确认源是否重复"
                }
                "已移动（跨盘，源已进回收站）：$oldPath -> $newPath"
            }
        } catch (e: Exception) {
            "重命名失败：${e.message}"
        }
    }

    /**
     * 复制文件或目录。
     * @param overwrite 目标已存在时是否覆盖
     */
    suspend fun copy(
        source: String,
        dest: String,
        confirm: suspend (String) -> Boolean,
        overwrite: Boolean = false
    ): String {
        guard(source)?.let { return "失败：$it" }
        guard(dest)?.let { return "失败：$it" }
        val src = File(source)
        val dst = File(dest)
        if (!src.exists()) return "失败：源不存在 $source"
        if (src.canonicalPath == dst.canonicalPath) return "失败：源和目标相同"
        if (dst.exists() && !overwrite) return "失败：目标已存在 $dest（如需覆盖请传 overwrite=true）"
        val kind = if (src.isDirectory) "目录" else "文件"
        if (!confirm("AI 请求复制$kind：\n从：$source\n到：$dest\n\n是否允许？")) {
            return "User rejected the copy"
        }
        // 覆盖目标前先备份到临时位置：复制失败可回滚，避免目标被硬删后数据丢失。
        var backup: File? = null
        return try {
            dst.parentFile?.mkdirs()
            if (dst.exists() && overwrite) {
                val bak = File(dst.parentFile, ".${dst.name}.furagent-bak-${System.currentTimeMillis()}")
                // 备份必须成功后才认账：否则后续回滚会还原出一个不存在/不完整的备份，
                // 覆盖失败时原目标永久丢失。
                val bakOk = if (dst.isDirectory) dst.copyRecursively(bak, overwrite = true)
                else { dst.copyTo(bak, overwrite = true); bak.exists() && bak.length() == dst.length() }
                if (!bakOk) return "复制失败：无法备份已存在的目标 $dest，已中止以免覆盖后无法还原"
                backup = bak
            }
            val ok = if (src.isDirectory) {
                src.copyRecursively(dst, overwrite = overwrite)
            } else {
                src.copyTo(dst, overwrite = overwrite)
                dst.exists() && dst.length() == src.length()
            }
            if (!ok) {
                // 复制失败：先删残留，再把备份还原，最后才报错。
                if (dst.exists()) { if (dst.isDirectory) dst.deleteRecursively() else dst.delete() }
                backup?.let { bak ->
                    if (bak.exists()) {
                        if (bak.isDirectory) bak.copyRecursively(dst, overwrite = true)
                        else bak.copyTo(dst, overwrite = true)
                    }
                }
                return "复制失败：目标未通过完整性校验，已尝试还原原有目标（源未改动）"
            }
            backup?.let { bak ->
                if (bak.exists()) {
                    if (bak.isDirectory) bak.deleteRecursively() else bak.delete()
                }
            }
            if (src.isDirectory) "已复制目录：$source -> $dest"
            else "已复制：$source -> $dest（${formatBytes(dst.length())}）"
        } catch (e: Exception) {
            // 异常路径同样尽力还原目标
            backup?.let { bak ->
                if (bak.exists()) {
                    try {
                        if (dst.exists()) { if (dst.isDirectory) dst.deleteRecursively() else dst.delete() }
                        if (bak.isDirectory) bak.copyRecursively(dst, overwrite = true)
                        else bak.copyTo(dst, overwrite = true)
                    } catch (_: Exception) { }
                }
            }
            "复制失败：${e.message}"
        }
    }

    private fun preview(content: String, limit: Int = 200): String =
        if (content.length > limit) content.take(limit) + "..." else content

    private fun formatBytes(b: Long): String = when {
        b >= 1024 * 1024 -> "${b / (1024 * 1024)}MB"
        b >= 1024 -> "${b / 1024}KB"
        else -> "${b}B"
    }
}
