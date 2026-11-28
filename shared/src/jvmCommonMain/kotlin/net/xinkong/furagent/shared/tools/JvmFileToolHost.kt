package net.xinkong.furagent.shared.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.util.describe
import net.xinkong.furagent.shared.util.formatFileSize
import java.io.File

/**
 * JVM 双端共用的 ToolHost 文件系统实现。
 *
 * Android 与桌面同属 JVM，文件 IO / 目录遍历 / 代码导航的语义完全一致；
 * 仅路径解析、日志 sink、回收站位置、KV 存储因平台而异，留给子类实现。
 *
 */
abstract class JvmFileToolHost : ToolHost {

    /** 回收站根目录（平台各自的位置）。 */
    protected abstract val trashRoot: File

    override fun now(): Long = System.currentTimeMillis()

    override fun log(tag: String, message: String) {
        ToolLogger.log(tag, message)
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        try { File(path).exists() } catch (_: Exception) { false }
    }

    override suspend fun isDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        try { File(path).isDirectory } catch (_: Exception) { false }
    }

    override suspend fun fileSize(path: String): Long = withContext(Dispatchers.IO) {
        try {
            val f = File(path)
            if (f.exists()) f.length() else -1L
        } catch (_: Exception) { -1L }
    }

    override suspend fun readTextFile(path: String): String? = withContext(Dispatchers.IO) {
        try {
            File(path).readText(Charsets.UTF_8)
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "读取文本文件失败：$path - ${e.describe}")
            null
        }
    }

    override suspend fun readBytes(path: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            File(path).readBytes()
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "读取二进制文件失败：$path - ${e.describe}")
            null
        }
    }

    override suspend fun writeTextFile(path: String, content: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val f = File(path)
            f.parentFile?.mkdirs()
            f.writeText(content, Charsets.UTF_8)
            true
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "写入文本文件失败：$path - ${e.describe}")
            false
        }
    }

    override suspend fun writeBytes(path: String, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        try {
            val f = File(path)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
            true
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "写入二进制文件失败：$path（${data.size} 字节） - ${e.describe}")
            false
        }
    }

    override suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            File(path).delete()
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "删除文件失败：$path - ${e.describe}")
            false
        }
    }

    override fun trashDir(): String? = trashRoot.absolutePath

    override suspend fun moveToTrash(path: String): TrashResult = withContext(Dispatchers.IO) {
        TrashHelper.moveToTrash(File(path), trashRoot)
    }

    override suspend fun listDirectory(path: String): List<FileEntry>? = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)
            if (!dir.isDirectory) return@withContext null
            val files = dir.listFiles() ?: return@withContext null
            files.map { f ->
                FileEntry(
                    name = f.name,
                    isDirectory = f.isDirectory,
                    size = if (f.isFile) f.length() else 0L,
                    absolutePath = f.absolutePath
                )
            }
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "列出目录失败：$path - ${e.describe}")
            null
        }
    }

    /** 用 Sequence.take 在达到上限后提前停止遍历，避免扫完 5 万个文件。 */
    override suspend fun searchFiles(
        root: String, keyword: String, maxResults: Int, nameRegex: Regex?
    ): List<String> = withContext(Dispatchers.IO) {
        try {
            val rootFile = File(root)
            if (!rootFile.exists() || !rootFile.isDirectory) return@withContext emptyList()
            var visited = 0
            rootFile.walkTopDown()
                .maxDepth(15)
                .onEnter { visited++; visited < 50000 && it.canRead() }
                .filter { it.isFile && (nameRegex?.matches(it.name) ?: it.name.contains(keyword, ignoreCase = true)) }
                .map { it.absolutePath }
                .take(maxResults)
                .toList()
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "搜索文件失败：$root（keyword=$keyword） - ${e.describe}")
            emptyList()
        }
    }

    override suspend fun ensureParentDir(path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            File(path).parentFile?.mkdirs()
            true
        } catch (e: Exception) {
            ToolLogger.log("ToolHost", "创建父目录失败：$path - ${e.describe}")
            false
        }
    }

    override fun formatSize(bytes: Long): String = formatFileSize(bytes)

    override suspend fun readTextLines(path: String, offset: Int, limit: Int): List<TextLine>? =
        ToolCodeNav.readTextLines(path, offset, limit)

    override suspend fun textLineCount(path: String): Int = ToolCodeNav.textLineCount(path)

    override suspend fun readTailLines(path: String, tailLines: Int): Pair<Int, List<TextLine>>? =
        ToolCodeNav.readTailLines(path, tailLines)

    override suspend fun searchInFiles(
        root: String, keyword: String, regex: Boolean, nameGlob: String,
        maxResults: Int, maxFileSize: Long, contextLines: Int, maxDepth: Int
    ): List<ContentMatch> = ToolCodeNav.searchInFiles(
        root, keyword, regex, nameGlob, maxResults, maxFileSize, contextLines, maxDepth
    ) { msg -> log("ToolHost", msg) }
}
