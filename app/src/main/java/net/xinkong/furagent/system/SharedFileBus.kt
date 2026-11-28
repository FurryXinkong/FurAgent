package net.xinkong.furagent.system

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.util.SharedFileIngest
import java.io.File

/**
 * 分享文件接收总线：把 ACTION_SEND(_MULTIPLE) 的 content:// URI 落盘、分类、读文本，
 * 结果放进 pending，由聊天页 Composable 消费（填输入框 / 加图片附件）。
 *
 * 为什么用 Bus 而不是直接调 sendMessageInternal：
 *  分享可能发生在 onCreate（冷启动）或 onNewIntent（已在后台），此时 Composable 尚未组合完，
 *  拿不到 sendMessageInternal 这个局部函数。用 pending 队列解耦，Composable 组合后自行消费。
 */
object SharedFileBus {

    /** 一个落盘后的分享文件：真实路径 + 展示名 + 字节数。 */
    data class SharedFile(
        val path: String,
        val name: String,
        val size: Long
    )

    data class PendingShare(
        val text: String,
        val imagePaths: List<String>,
        /** 落盘后的文件清单：分享入口现在只走"发送到电脑"，不再填输入框发给 AI。 */
        val files: List<SharedFile> = emptyList(),
        val token: Long = System.currentTimeMillis()
    )

    private var _pending by mutableStateOf<PendingShare?>(null)
    val pending: PendingShare? get() = _pending

    /** 从 intent 里抽出所有分享的 URI（单个 + 多个都支持）。 */
    fun urisFrom(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val list = mutableListOf<Uri>()
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { list += it }
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list += it }
        return list.distinct()
    }

    fun isShareIntent(intent: Intent?): Boolean = when (intent?.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> true
        else -> false
    }

    /**
     * 在后台线程处理分享：落盘到 cacheDir/share_*，分类，文本类读正文。
     * 结果写回 pending（Compose state 必须主线程写）。
     */
    suspend fun receive(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val images = mutableListOf<String>()
        val items = mutableListOf<SharedFileIngest.IngestItem>()
        val sharedFiles = mutableListOf<SharedFile>()
        val failures = mutableListOf<String>()

        withContext(Dispatchers.IO) {
            uris.forEachIndexed { idx, uri ->
                try {
                    val hint = displayName(context, uri)
                    val ext = SharedFileIngest.extOf(hint)
                    val dst = File(
                        context.cacheDir,
                        "share_${System.currentTimeMillis()}_${idx}.${ext.ifBlank { "bin" }}"
                    )
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        dst.outputStream().use { output -> input.copyTo(output) }
                    } ?: run {
                        failures += hint
                        return@forEachIndexed
                    }
                    if (!dst.exists() || dst.length() == 0L) {
                        failures += hint
                        return@forEachIndexed
                    }

                    val kind = SharedFileIngest.classify(hint, dst.length())
                    val inline = if (kind == SharedFileIngest.Kind.INLINE_TEXT) {
                        runCatching { dst.readText(Charsets.UTF_8).take(1_000_000) }.getOrNull()
                    } else null
                    items += SharedFileIngest.IngestItem(dst.absolutePath, hint, kind, inline)
                    sharedFiles += SharedFile(dst.absolutePath, hint, dst.length())
                    if (kind == SharedFileIngest.Kind.IMAGE) images += dst.absolutePath
                } catch (e: Exception) {
                    AgentLogger.log(
                        "ERR",
                        "处理分享文件失败：${e.describe}"
                    )
                    failures += uri.toString()
                }
            }
        }

        val finalText = buildString {
            if (failures.isNotEmpty()) {
                append("（有 ${failures.size} 个文件读取失败，已跳过）")
            }
            val userText = if (isNotBlank()) toString() else ""
            append(SharedFileIngest.buildUserText(userText, items))
        }

        if (finalText.isBlank() && images.isEmpty()) return
        withContext(Dispatchers.Main) {
            _pending = PendingShare(text = finalText.trim(), imagePaths = images, files = sharedFiles)
        }
    }

    /** 消费后清空，避免旋转屏幕重复填入。 */
    fun consume() {
        _pending = null
    }

    private fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                val name = cursor.getString(idx)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment?.substringAfter(':') ?: "shared_file"
    }
}
