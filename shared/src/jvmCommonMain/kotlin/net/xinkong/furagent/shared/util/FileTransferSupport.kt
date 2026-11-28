package net.xinkong.furagent.shared.util

import java.io.File

/**
 * 跨端文件传输共享辅助：目录批量发送时的文件收集与相对路径计算。
 *
 * 双端 HTTP /upload 端点都接受 dir 参数（相对接收目录的子目录，自动 mkdirs），
 * 因此「发送目录」= 逐文件上传 + dir=该文件相对根目录的父路径，
 * 在接收端即可还原整棵目录树，无需调用方逐个文件手动发送。
 */
object FileTransferSupport {
    /** 单次目录传输的文件数上限：防止误选大目录产生海量 HTTP 请求。 */
    const val MAX_DIR_FILES = 500

    /** 收集目录内全部普通文件；超限返回 null，由调用方给出明确报错。 */
    fun collectTransferFiles(root: File): List<File>? {
        val files = root.walkTopDown().filter { it.isFile }.toList()
        return if (files.size > MAX_DIR_FILES) null else files
    }

    /**
     * 文件相对根目录的父目录路径（/ 分隔），作为 HTTP upload 的 dir 参数。
     * 单文件传空串；目录直属文件也返回空串（落接收目录根）。
     */
    fun relativeDir(root: File, file: File, isDir: Boolean): String {
        if (!isDir) return ""
        val parent = file.parentFile ?: return ""
        val rootPath = root.absolutePath.trimEnd('/', '\\')
        return parent.absolutePath.removePrefix(rootPath)
            .trimStart('/', '\\')
            .replace('\\', '/')
    }
}
