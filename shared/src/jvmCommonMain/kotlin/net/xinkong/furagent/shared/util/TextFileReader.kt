package net.xinkong.furagent.shared.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 双端共用的文本阅读器加载逻辑（jvmCommonMain，两端都是 JVM）。
 *
 * 按行迭代、最多取前 [MAX_LINES] 行，避免把整块文本塞进一个 Text 导致组合卡死；
 * 同时拼接可复制全文与「是否还有更多」标记。异常统一转成 error 文本返回，不抛出。
 */
object TextFileReader {
    const val MAX_LINES = 20_000

    data class Result(
        val lines: List<String>,
        val hasMore: Boolean,
        val copyText: String,
        val error: String? = null
    )

    suspend fun load(path: String): Result = withContext(Dispatchers.IO) {
        try {
            val acc = ArrayList<String>()
            val buf = StringBuilder()
            var total = 0
            File(path).useLines { seq ->
                val iterator = seq.iterator()
                while (iterator.hasNext()) {
                    val line = iterator.next()
                    total++
                    if (acc.size < MAX_LINES) {
                        acc.add(line)
                        buf.append(line).append('\n')
                    }
                }
            }
            Result(acc, total > acc.size, buf.toString(), null)
        } catch (e: Exception) {
            Result(emptyList(), false, "", e.describe)
        }
    }
}
