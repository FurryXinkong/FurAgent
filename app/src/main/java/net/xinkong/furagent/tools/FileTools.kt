package net.xinkong.furagent.tools

import android.content.Context
import kotlinx.coroutines.*
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.AgentSession
import net.xinkong.furagent.core.ConfirmationBroker
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.shared.tools.BatchTargets
import net.xinkong.furagent.shared.tools.TrashHelper
import net.xinkong.furagent.shared.util.DownloadEngine
import net.xinkong.furagent.shared.util.DownloadSnapshot
import net.xinkong.furagent.shared.util.DownloadSpeedTracker
import net.xinkong.furagent.shared.util.formatFileSize
import net.xinkong.furagent.system.DownloadProgressBus
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object FileTools {

    private val RE_WHITESPACE = Regex("""\s+""")

    val TOOLS = setOf("file_op", "zip", "base64", "download_file")

    // 大小上限（从 ToolRegistry.kt 顶部移入）

    // 这几个常量只被 FileTools 使用，放在通用 ToolRegistry 里是历史遗留。
    // 移到本类内部，作用域更清晰。
    private const val MAX_ZIP_TOTAL_BYTES = 512L * 1024 * 1024
    private const val MAX_UNZIP_TOTAL_BYTES = 1024L * 1024 * 1024
    private const val MAX_BASE64_DECODE_BYTES = 32L * 1024 * 1024

    // 公共辅助

    /**
     * 弹确认。
     * 返回 null 表示通过（或未开启确认），非 null 是要返回给 AI 的拒绝文案。
     */
    private suspend fun confirmOrReject(
        enabled: Boolean,
        title: String,
        message: String,
        rejectMessage: String
    ): String? {
        if (!enabled) return null
        val approved = ConfirmationBroker.request(title, message)
        return if (approved) null else rejectMessage
    }

    private fun previewText(content: String, limit: Int = 200): String =
        if (content.length > limit) content.take(limit) + "..." else content

    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String = when (name) {
        "file_op" -> doFileOp(args, context, settings)
        "zip" -> doZip(args, settings)
        "base64" -> doBase64(args, settings)
        "download_file" -> doDownloadFile(args, context, settings)
        else -> "未实现的文件工具：$name"
    }

    private suspend fun doFileOp(args: JSONObject, context: Context, settings: AppSettings): String {
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "delete" -> doDelete(args, context, settings)
            "create" -> doCreate(args, settings)
            "rename" -> doRename(args, settings)
            "copy" -> doCopy(args, settings)
            "edit" -> doEdit(args, settings)
            else -> "失败：op 只能是 create / delete / rename / copy / edit"
        }
    }

    private suspend fun doZip(args: JSONObject, settings: AppSettings): String {
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "zip" -> doZipFiles(args, settings)
            "unzip" -> doUnzipFile(args, settings)
            else -> "失败：op 只能是 zip / unzip"
        }
    }

    private suspend fun doBase64(args: JSONObject, settings: AppSettings): String {
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "decode" -> doDecodeBase64(args, settings)
            "encode" -> doEncodeBase64(args, settings)
            else -> "失败：op 只能是 decode / encode"
        }
    }

    // file_op 实现

    private suspend fun doDelete(args: JSONObject, context: Context, settings: AppSettings): String {
        val resolved = BatchTargets.resolve(args) { raw ->
            val p = normalizeAlias(raw)
            if (PathGuard.check(p, settings) != null) null else p
        }
        if (!resolved.ok) return "删除失败：${resolved.error}"
        val targets = resolved.targets

        val preview = if (targets.size <= 12) targets.joinToString("\n") else
            targets.take(12).joinToString("\n") + "\n… 等共 ${targets.size} 项"
        confirmOrReject(
            enabled = settings.requireConfirmDelete,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_bulk_delete"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_p_n_p_n_n", targets.size, preview),
            rejectMessage = "User rejected the deletion; file unchanged"
        )?.let { return it }

        val trashDir = File(context.filesDir, "temp/trash")
        var okCount = 0
        var failCount = 0
        val details = StringBuilder()
        for (path in targets) {
            val file = File(path)
            if (!file.exists()) {
                failCount++
                details.append("✗ $path（不存在）\n")
                continue
            }
            try {
                val r = TrashHelper.moveToTrash(file, trashDir)
                if (r.ok) {
                    okCount++
                    details.append("✓ $path\n")
                } else {
                    failCount++
                    details.append("✗ $path（${r.message}）\n")
                }
            } catch (e: Exception) {
                failCount++
                details.append("✗ $path（${e.message}）\n")
                AgentLogger.log(
                    "ERR",
                    "批量删除失败（$path）：${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
        val header = "批量删除完成：成功 $okCount，失败 $failCount\n" +
            "回收站位置：${trashDir.absolutePath}\n\n"
        return header + details.toString().trim()
    }

    private suspend fun doCreate(args: JSONObject, settings: AppSettings): String {
        val path = normalizeAlias(args.optString("path", ""))
        val content = args.optString("content", "")
        PathGuard.check(path, settings)?.let { return it }
        val file = File(path)
        if (file.exists()) return "失败：文件已存在，如需修改请用 op=edit"

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_file_creation"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_n_p_n_n_n_p_n_n", path, previewText(content)),
            rejectMessage = "User rejected the creation; file not created"
        )?.let { return it }

        return try {
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
            "已创建文件：$path（${content.length} 字符）"
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "创建文件失败（$path）：${e.javaClass.simpleName}: ${e.message}"
            )
            "创建失败：${e.message}"
        }
    }

    private suspend fun doRename(args: JSONObject, settings: AppSettings): String {
        val oldPath = normalizeAlias(args.optString("old_path", ""))
        val newPath = normalizeAlias(args.optString("new_path", ""))
        PathGuard.check(oldPath, settings)?.let { return it }
        PathGuard.check(newPath, settings)?.let { return it }
        val oldFile = File(oldPath)
        if (!oldFile.exists()) return "失败：源文件不存在 $oldPath"
        val newFile = File(newPath)
        if (newFile.exists()) return "失败：目标路径已存在 $newPath"

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_rename"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_n_p_n_p_n_n", oldPath, newPath),
            rejectMessage = "User rejected the rename; file unchanged"
        )?.let { return it }

        return try {
            newFile.parentFile?.mkdirs()
            if (oldFile.renameTo(newFile)) {
                "已重命名：$oldPath -> $newPath"
            } else {
                // renameTo 跨文件系统必然失败，并不一定是权限问题。降级为复制+校验，保留源。
                val copied = try {
                    if (oldFile.isDirectory) oldFile.copyRecursively(newFile, overwrite = false)
                    else { oldFile.copyTo(newFile, overwrite = false); newFile.exists() && newFile.length() == oldFile.length() }
                } catch (_: Exception) { false }
                if (copied) {
                    "已复制重命名（跨存储或 rename 受限，源文件保留）：$oldPath -> $newPath。如确认无需源文件，可再用 delete 删除。"
                } else {
                    "失败：重命名未成功（可能是跨存储卷或目标不可写，并非仅权限问题），源文件未动"
                }
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "重命名失败（$oldPath -> $newPath）：${e.javaClass.simpleName}: ${e.message}"
            )
            "重命名失败：${e.message}"
        }
    }

    private suspend fun doCopy(args: JSONObject, settings: AppSettings): String {
        val src = normalizeAlias(args.optString("source", ""))
        val dst = normalizeAlias(args.optString("dest", ""))
        PathGuard.check(src, settings)?.let { return it }
        PathGuard.check(dst, settings)?.let { return it }
        val srcFile = File(src)
        if (!srcFile.exists()) return "失败：源不存在 $src"
        val dstFile = File(dst)
        val overwrite = args.optBoolean("overwrite", false)
        if (dstFile.exists() && !overwrite) return "失败：目标已存在 $dst（如要覆盖请传 overwrite=true）"
        val isDir = srcFile.isDirectory

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_copy"),
            message = net.xinkong.furagent.shared.i18n.Localization.t(
                "ui.confirm_copy_msg",
                if (isDir) net.xinkong.furagent.shared.i18n.Localization.t("ui.directory")
                else net.xinkong.furagent.shared.i18n.Localization.t("ui.file"),
                src, dst,
                if (overwrite) net.xinkong.furagent.shared.i18n.Localization.t("ui.overwrite_hint") else ""
            ),
            rejectMessage = "User rejected the copy"
        )?.let { return it }

        return try {
            dstFile.parentFile?.mkdirs()
            if (isDir) {
                srcFile.copyRecursively(dstFile, overwrite = overwrite)
                "已复制目录：$src -> $dst"
            } else {
                srcFile.copyTo(dstFile, overwrite = overwrite)
                "已复制：$src -> $dst（${formatFileSize(dstFile.length())}）"
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "复制文件失败（$src -> $dst）：${e.javaClass.simpleName}: ${e.message}"
            )
            "复制失败：${e.message}（跨存储/权限问题可改用 rename 的跨盘降级）"
        }
    }

    private suspend fun doEdit(args: JSONObject, settings: AppSettings): String {
        val path = normalizeAlias(args.optString("path", ""))
        val content = args.optString("content", "")
        PathGuard.check(path, settings)?.let { return it }
        val file = File(path)
        if (!file.exists()) return "失败：文件不存在 $path"
        if (file.isDirectory) return "失败：这是一个目录而非文件 $path"

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_file_edit"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_n_p_n_n_n_p_n_n_2", path, previewText(content)),
            rejectMessage = "User rejected the edit; file unchanged"
        )?.let { return it }

        return try {
            file.writeText(content, Charsets.UTF_8)
            "已更新文件：$path（${content.length} 字符）"
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "编辑文件失败（$path）：${e.javaClass.simpleName}: ${e.message}"
            )
            "编辑失败：${e.message}"
        }
    }

    // zip 实现

    private suspend fun doZipFiles(args: JSONObject, settings: AppSettings): String {
        val sourceDir = normalizeAlias(args.optString("source_dir", ""))
        val outputZip = normalizeAlias(args.optString("output_zip", ""))
        PathGuard.check(sourceDir, settings)?.let { return it }
        PathGuard.check(outputZip, settings)?.let { return it }
        val src = File(sourceDir)
        if (!src.exists()) return "失败：源目录不存在 $sourceDir"
        if (!src.isDirectory) return "失败：源不是目录 $sourceDir"
        if (File(outputZip).exists()) return "失败：目标 zip 已存在 $outputZip"

        var totalBytes = 0L
        src.walkTopDown().forEach {
            if (it.isFile) {
                totalBytes += it.length()
                if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                    return "失败：源目录总大小 ${formatFileSize(totalBytes)} 超过上限 ${formatFileSize(MAX_ZIP_TOTAL_BYTES)}"
                }
            }
        }

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_compression"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_n_p_n_p_n_p_n_n", sourceDir, outputZip, formatFileSize(totalBytes)),
            rejectMessage = "User rejected the compression"
        )?.let { return it }

        return try {
            val outFile = File(outputZip)
            var count = 0
            withContext(Dispatchers.IO) {
                outFile.parentFile?.mkdirs()
                val base = src.canonicalPath + File.separator
                ZipOutputStream(FileOutputStream(outFile)).use { zos ->
                    src.walkTopDown().forEach { f ->
                        if (f.isFile) {
                            val rel = f.canonicalPath.removePrefix(base)
                                .replace(File.separatorChar, '/')
                            zos.putNextEntry(ZipEntry(rel))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                            count++
                        }
                    }
                }
            }
            "已压缩 $count 个文件到：$outputZip（${formatFileSize(outFile.length())}）"
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            AgentLogger.log(
                "ERR",
                "压缩失败（$sourceDir -> $outputZip）：${e.javaClass.simpleName}: ${e.message}"
            )
            "压缩失败：${e.message}"
        }
    }

    private suspend fun doUnzipFile(args: JSONObject, settings: AppSettings): String {
        val zipPath = normalizeAlias(args.optString("zip_path", ""))
        val targetDir = normalizeAlias(args.optString("target_dir", ""))
        PathGuard.check(zipPath, settings)?.let { return it }
        PathGuard.check(targetDir, settings)?.let { return it }
        val zip = File(zipPath)
        if (!zip.exists()) return "失败：zip 不存在 $zipPath"
        if (!zip.isFile) return "失败：不是文件 $zipPath"

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_extraction"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_n_p_n_p_n_n_2", zipPath, targetDir),
            rejectMessage = "User rejected the extraction"
        )?.let { return it }

        return try {
            val target = File(targetDir)
            var count = 0
            var totalWritten = 0L
            withContext(Dispatchers.IO) {
                target.mkdirs()
                val targetCanonical = target.canonicalPath + File.separator
                ZipInputStream(FileInputStream(zip)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(target, entry.name)
                        if (!outFile.canonicalPath.startsWith(targetCanonical)) {
                            throw SecurityException("非法路径：${entry.name}")
                        }
                        if (entry.isDirectory) outFile.mkdirs()
                        else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { out ->
                                val buf = ByteArray(8192)
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    totalWritten += n
                                    if (totalWritten > MAX_UNZIP_TOTAL_BYTES) {
                                        throw SecurityException(
                                            "解压总大小超过上限 ${formatFileSize(MAX_UNZIP_TOTAL_BYTES)}"
                                        )
                                    }
                                    out.write(buf, 0, n)
                                }
                            }
                            count++
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            "已解压 $count 个文件到：$targetDir"
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            AgentLogger.log(
                "ERR",
                "解压失败（$zipPath -> $targetDir）：${e.javaClass.simpleName}: ${e.message}"
            )
            "解压失败：${e.message}"
        }
    }

    // base64 实现

    private suspend fun doDecodeBase64(args: JSONObject, settings: AppSettings): String {
        val rawContent = args.optString("content", "").trim()
        val savePath = normalizeAlias(args.optString("save_path", ""))
        if (rawContent.isBlank()) return "失败：未提供 base64 内容"
        if (savePath.isBlank()) return "失败：未提供保存路径"
        PathGuard.check(savePath, settings)?.let { return it }

        var base64 = if (rawContent.startsWith("data:")) {
            rawContent.substringAfter(",", "")
        } else rawContent

        base64 = base64.replace(RE_WHITESPACE, "")
        base64 = base64.replace('-', '+').replace('_', '/')
        val mod = base64.length % 4
        if (mod != 0) base64 += "=".repeat(4 - mod)
        if (base64.isBlank()) return "失败：base64 内容为空"

        val bytes: ByteArray = try {
            android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            try {
                android.util.Base64.decode(
                    base64,
                    android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
                )
            } catch (e2: Exception) {
                AgentLogger.log(
                    "ERR",
                    "base64 解码失败（长度 ${base64.length}）：${e2.javaClass.simpleName}: ${e2.message}"
                )
                return "失败：base64 格式不正确（${base64.length} 字符）。"
            }
        }

        if (bytes.isEmpty()) return "失败：解码结果为空"
        if (bytes.size > MAX_BASE64_DECODE_BYTES) {
            return "失败：解码结果 ${formatFileSize(bytes.size.toLong())} 超过上限 ${formatFileSize(MAX_BASE64_DECODE_BYTES)}"
        }

        val isPng = bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        val isJpeg = bytes.size >= 2 &&
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        val isGif = bytes.size >= 6 &&
                bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()
        val isWebp = bytes.size >= 12 &&
                bytes[0] == 0x52.toByte() && bytes[8] == 0x57.toByte()
        val looksLikeImage = isPng || isJpeg || isGif || isWebp

        // 32 字节阈值：真正的最小合法图片（如 1x1 PNG/GIF）常在 32~100 字节，
        // 旧阈值 512 会误拒合法图片。只拦截只有魔术头、明显是编造的极小数据。
        if (looksLikeImage && bytes.size < 32) {
            return "失败：数据只有 ${bytes.size} 字节，仅有图片魔术头而不像完整图片。" +
                    "请检查 base64 内容是否完整、是否被截断；不要只凭魔术字节编造图片数据。"
        }

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_decoded_file_save"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_ai_base64_n_p_n_n_p_n_n", savePath, bytes.size),
            rejectMessage = "User rejected the save"
        )?.let { return it }

        return withContext(Dispatchers.IO) {
            try {
                val f = File(savePath)
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
                val extra = if (looksLikeImage) {
                    VisionHelper.pushPendingImage(savePath)
                    "\n已自动附加到下一轮上下文，你可以直接看到图片内容。"
                } else ""
                "已解码并保存：$savePath（${formatFileSize(bytes.size.toLong())}）$extra"
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "保存 base64 解码结果失败（$savePath）：${e.javaClass.simpleName}: ${e.message}"
                )
                "保存失败：${e.message}"
            }
        }
    }

    private fun doEncodeBase64(args: JSONObject, settings: AppSettings): String {
        val path = normalizeAlias(args.optString("path", ""))
        val maxSizeKb = args.optInt("max_size_kb", 512).coerceIn(1, 4096)
        if (path.isBlank()) return "失败：未提供文件路径"
        PathGuard.check(path, settings)?.let { return it }
        val file = File(path)
        if (!file.exists()) return "失败：文件不存在 $path"
        if (!file.isFile) return "失败：不是文件 $path"
        val sizeKb = file.length() / 1024
        if (sizeKb > maxSizeKb) {
            return "失败：文件过大（${formatFileSize(file.length())}），超过上限 ${maxSizeKb}KB"
        }
        return try {
            val bytes = file.readBytes()
            val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val mime = when (file.extension.lowercase(Locale.ROOT)) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "pdf" -> "application/pdf"
                "txt" -> "text/plain"
                else -> "application/octet-stream"
            }
            "文件：$path\n大小：${formatFileSize(file.length())}\nMIME：$mime\nbase64：\ndata:$mime;base64,$base64"
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "base64 编码失败（$path）：${e.javaClass.simpleName}: ${e.message}"
            )
            "编码失败：${e.message}"
        }
    }

    // download_file

    private suspend fun doDownloadFile(
        args: JSONObject,
        context: Context,
        settings: AppSettings
    ): String {
        val url = args.optString("url", "").trim()
        val savePath = normalizeAlias(args.optString("save_path", ""))
        if (url.isBlank()) return "失败：未提供 URL"
        if (savePath.isBlank()) return "失败：未提供保存路径"
        PathGuard.check(savePath, settings)?.let { return it }
        val target = File(savePath)

        val threads = args.optInt("threads", 1).coerceIn(1, 32)
        val proxy = args.optString("proxy", "").trim().ifBlank { null }
        val resume = args.optBoolean("resume", false)

        if (target.exists() && !resume) return "失败：目标文件已存在 $savePath"

        confirmOrReject(
            enabled = settings.requireConfirmWrite,
            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_confirm_download"),
            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_download_header", url, savePath) +
                    (if (threads > 1) net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_download_threads", threads) else "") +
                    (if (proxy != null) net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_download_proxy", net.xinkong.furagent.shared.util.DownloadEngine.redactProxy(proxy)) else "") +
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_allow_suffix"),
            rejectMessage = "User rejected the download"
        )?.let { return it }

        val fileName = target.name
        // 申请专属通知槽位，并行下载时互不覆盖
        val slotKey = target.absolutePath
        val slot = net.xinkong.furagent.system.NotificationHelper
            .acquireDownloadSlot(slotKey)
        val busId = "$slotKey@${System.currentTimeMillis()}"
        DownloadProgressBus.begin(busId, fileName)

        return withContext(Dispatchers.IO) {
            try {
                // 记下当前取消代际：用户点「停止」时 AgentSession.cancelAll() 会递增代际，
                // 引擎的 isCancelled 回调据此中断下载。
                val gen = AgentSession.currentGeneration()

                // 进度通知节流：最多每 300ms 刷一次。
                // DownloadEngine 多线程下载时 onProgress 回调非常密集，
                // 每次都 notify() 是跨进程 IPC，会拖慢下载并卡 UI。
                var lastNotifyAt = 0L
                var lastLoggedPct = -1
                // 通知 300ms 节流，速度采样也用 300ms，避免通知里显示上一拍的旧速度
                val speedTracker = DownloadSpeedTracker(intervalMs = 300L) { done, total, bps ->
                    DownloadProgressBus.update(
                        DownloadSnapshot(busId, fileName, done, total, bps)
                    )
                }

                val result = DownloadEngine.download(
                    url = url,
                    target = target,
                    threads = threads,
                    proxy = proxy,
                    resume = resume,
                    onProgress = { done, total ->
                        speedTracker.onProgress(done, total)
                        val bps = DownloadProgressBus.current()
                            .firstOrNull { it.id == busId }?.speedBps ?: 0L
                        // 日志按 10% 一档打，避免刷屏
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt()
                            if (pct / 10 != lastLoggedPct / 10) {
                                lastLoggedPct = pct
                                AgentLogger.log(
                                    "INFO",
                                    "下载中：${formatFileSize(done)} / ${formatFileSize(total)}（$pct%）"
                                )
                            }
                        }
                        // 通知按 300ms 节流
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyAt >= 300L || (total > 0 && done >= total)) {
                            lastNotifyAt = now
                            net.xinkong.furagent.system.NotificationHelper
                                .showDownloadProgress(context, fileName, done, total, bps, slot)
                        }
                    },
                    isCancelled = { AgentSession.isCancelled(gen) },
                    onCallCreated = { call -> AgentSession.setCall(call) }
                )

                DownloadProgressBus.finish(busId)
                // 无论成败都撤掉进度通知，避免残留一条卡住的进度条
                net.xinkong.furagent.system.NotificationHelper
                    .cancelDownloadProgress(context, slot)

                if (!result.ok) {
                    "失败：${result.message}"
                } else {
                    val note = buildString {
                        append("已下载：$savePath（${formatFileSize(result.bytes)}）")
                        if (result.threadsUsed > 1) append("，${result.threadsUsed} 线程")
                        else if (threads > 1) append("，单线程（服务器不支持 Range 或文件过小）")
                        if (proxy != null) append("，经代理 ${net.xinkong.furagent.shared.util.DownloadEngine.redactProxy(proxy)}")
                    }
                    // 完成通知：持久留在通知栏，点击跳到下载目录，另有「打开文件」动作。
                    // 用路径 hash 作独立 ID，不复用 slot —— slot 会被后续下载拿走，
                    // 复用会让"下载完成"通知被下一次下载的进度覆盖，留不到用户清理。
                    net.xinkong.furagent.system.NotificationHelper
                        .showCompletionNotification(
                            context = context,
                            notificationId = net.xinkong.furagent.system.NotificationHelper
                                .fileNotificationId(target.absolutePath),
                            title = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_download_complete"),
                            message = net.xinkong.furagent.shared.i18n.Localization.t("ui.confirm_msg_p_p", target.name, formatFileSize(result.bytes)),
                            folder = target.parentFile,
                            file = target
                        )
                    note
                }
            } catch (e: Exception) {
                DownloadProgressBus.finish(busId)
                net.xinkong.furagent.system.NotificationHelper
                    .cancelDownloadProgress(context, slot)
                AgentLogger.log(
                    "ERR",
                    "下载文件失败（$url -> $savePath）：${e.javaClass.simpleName}: ${e.message}"
                )
                "下载失败：${e.message}"
            } finally {
                // 归还槽位，让 ID 可被后续下载复用
                net.xinkong.furagent.system.NotificationHelper
                    .releaseDownloadSlot(slotKey)
            }
        }
    }
}