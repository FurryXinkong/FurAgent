package net.xinkong.furagent.shared.util

/**
 * 下载进度快照：双端共用的最小展示模型。
 * 速度由 [DownloadSpeedTracker] 计算，进度与 ETA 由本类派生。
 */
data class DownloadSnapshot(
    val id: String,
    val fileName: String,
    val downloaded: Long,
    val total: Long,
    val speedBps: Long,
    val finished: Boolean = false,
    val failed: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f

    val etaSeconds: Long
        get() {
            if (speedBps <= 0 || total <= 0) return -1L
            val remain = total - downloaded
            return if (remain <= 0) 0L else remain / speedBps
        }
}

/**
 * 把 DownloadEngine 的 (done,total) 回调换算出平滑速度。
 *
 * 为什么单独做：引擎本身只报字节数，两端原先各自算速度，桌面端 download_file
 * 走旁路时甚至完全没传速度，UI 里速度恒为 0。这里给两端一个共享、无副作用的口径。
 */
class DownloadSpeedTracker(
    private val intervalMs: Long = 400L,
    private val onSample: (done: Long, total: Long, speedBps: Long) -> Unit,
) {
    private var lastAt = 0L
    private var lastBytes = 0L
    private var smoothedBps = 0L

    fun onProgress(done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (lastAt == 0L) {
            lastAt = now
            lastBytes = done
            onSample(done, total, 0L)
            return
        }
        val dt = now - lastAt
        if (dt < intervalMs && done < total) return
        val bytes = (done - lastBytes).coerceAtLeast(0L)
        val instant = if (dt > 0) bytes * 1000L / dt else 0L
        // 最后一帧常常只差几十 KB，dt 极短会算出虚高速度；沿用上一拍的平滑值。
        smoothedBps = when {
            total > 0 && done >= total -> smoothedBps
            smoothedBps <= 0L -> instant
            else -> (smoothedBps * 7 + instant) / 8
        }
        lastAt = now
        lastBytes = done
        onSample(done, total, smoothedBps)
    }

    fun reset() {
        lastAt = 0L
        lastBytes = 0L
        smoothedBps = 0L
    }

    companion object {
        fun formatSpeed(bps: Long): String = when {
            bps <= 0 -> "—"
            bps < 1024L -> "$bps B/s"
            bps < 1024L * 1024L -> "%.1f KB/s".format(bps / 1024.0)
            else -> "%.1f MB/s".format(bps / (1024.0 * 1024.0))
        }

        fun formatEta(seconds: Long): String = when {
            seconds < 0 -> "—"
            seconds < 60 -> "${seconds}s"
            seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
        }
    }
}
