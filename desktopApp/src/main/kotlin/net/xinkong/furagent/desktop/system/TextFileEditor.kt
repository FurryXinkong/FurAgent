package net.xinkong.furagent.desktop.system

import net.xinkong.furagent.shared.tools.BackupHelper
import net.xinkong.furagent.shared.tools.TrashHelper
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 右侧文件预览「快捷编辑」的读写封装。
 *
 * 约定：
 * - 编辑器内部统一使用 LF；保存时按原文件主行尾写回，避免整文件行尾被改写。
 * - 保留 UTF-8 BOM；保存前走 BackupHelper 留一份可回档副本。
 * - 写入采用同目录临时文件 + REPLACE_EXISTING，避免半截文件。
 */
object TextFileEditor {
    private const val BOM = "\uFEFF"

    data class Loaded(
        /** 已归一化为 LF 的正文（不含 BOM）。 */
        val text: String,
        val hasBom: Boolean,
        val crlf: Boolean
    )

    fun load(path: String): Result<Loaded> = runCatching {
        val f = File(path)
        require(f.isFile) { "文件不存在：$path" }
        val raw = f.readText(Charsets.UTF_8)
        val hasBom = raw.startsWith(BOM)
        val body = if (hasBom) raw.substring(1) else raw
        val crlfCount = body.windowed(2).count { it == "\r\n" }
        val lfCount = body.count { it == '\n' } - crlfCount
        Loaded(
            text = body.replace("\r\n", "\n").replace('\r', '\n'),
            hasBom = hasBom,
            crlf = crlfCount > lfCount
        )
    }

    fun save(path: String, editedLf: String, loaded: Loaded): Result<Unit> = runCatching {
        val target = File(path).absoluteFile
        require(target.isFile) { "文件不存在：$path" }

        val body = if (loaded.crlf) editedLf.replace("\n", "\r\n") else editedLf
        val bytes = (if (loaded.hasBom) BOM + body else body).toByteArray(Charsets.UTF_8)

        BackupHelper.backupDirFor(TrashHelper.defaultTrashDir().absolutePath)?.let { dir ->
            BackupHelper.backup(dir, target.absolutePath, "quick_edit") { target.readBytes() }
        }

        val tmp = File.createTempFile("furagent_edit_", ".tmp", target.parentFile)
        try {
            tmp.writeBytes(bytes)
            val moved = try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
                true
            } catch (_: Exception) {
                false
            }
            if (!moved) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }
}
