package net.xinkong.furagent.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.util.DateFormats
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

object VisionHelper {

    /**
     * 全局默认（当未显式设置压缩参数时使用）。
     */
    private const val DEFAULT_MAX_DIM = 1024
    private const val DEFAULT_JPEG_QUALITY = 70
    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

    /**
     * 当前生效的压缩参数（由 Agent.kt 每轮设置，来自 AppSettings）。
     * 用 volatile 保证跨线程可见。
     */
    @Volatile private var currentMaxDim: Int = DEFAULT_MAX_DIM
    @Volatile private var currentQuality: Int = DEFAULT_JPEG_QUALITY
    @Volatile private var currentEnabled: Boolean = true

    /**
     * 由 Agent 循环在启动时调用，把 settings.imageCompress 系列参数同步进来。
     * 避免 VisionHelper 依赖 AppSettings 造成循环依赖。
     */
    fun configureFromSettings(enabled: Boolean, quality: Int, maxDim: Int) {
        currentEnabled = enabled
        currentQuality = quality.coerceIn(30, 100)
        currentMaxDim = maxDim.coerceIn(320, 4096)
    }

    private val pending = ConcurrentLinkedQueue<String>()

    fun pushPendingImage(path: String) {
        if (path.isNotBlank()) pending.offer(path)
    }

    fun drainPendingImages(): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            val p = pending.poll() ?: break
            out.add(p)
        }
        return out
    }

    fun clearPendingImages() {
        pending.clear()
    }

    fun readAsDataUrl(path: String): String? {
        val file = File(path)
        if (!file.exists() || !file.isFile) return null
        return try {
            // compressToJpeg 返回的永远是 JPEG 字节，MIME 必须用 image/jpeg；
            // 只有压缩失败走 file.readBytes() 兜底时，才按原扩展名判断 MIME。
            val compressed = if (currentEnabled) {
                compressToJpeg(file)
            } else {
                // 关闭压缩时，仅对大图做硬性降采样，避免 token 爆炸
                val hardLimit = maxOf(currentMaxDim, 1920)
                compressToJpeg(file, maxDim = hardLimit, quality = 90)
            }
            val bytes = compressed ?: file.readBytes()
            if (bytes.isEmpty()) return null
            val mime = if (compressed != null) "image/jpeg"
            else if (path.endsWith(".png", ignoreCase = true)) "image/png" else "image/jpeg"
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            "data:$mime;base64,$b64"
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "读取图片为 data URL 失败（$path）：${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private fun compressToJpeg(
        file: File,
        maxDim: Int = currentMaxDim,
        quality: Int = currentQuality
    ): ByteArray? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

            var sample = 1
            while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

            var q = quality
            var bytes: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
                bytes = bos.toByteArray()
                q -= 15
            } while (bytes.size > MAX_IMAGE_BYTES && q >= 20)

            bmp.recycle()
            bytes
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "压缩图片失败（${file.absolutePath}）：${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    fun buildMultiModalUserMessage(text: String, imagePaths: List<String>): JSONObject {
        val validPaths = imagePaths.filter { File(it).exists() }
        if (validPaths.isEmpty()) {
            return JSONObject().apply {
                put("role", "user")
                put("content", text)
            }
        }

        val arr = JSONArray()
        if (text.isNotBlank()) {
            arr.put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            })
        }
        val failedImages = mutableListOf<String>()
        for (path in validPaths) {
            val dataUrl = readAsDataUrl(path)
            if (dataUrl == null) {
                failedImages += path
                continue
            }
            arr.put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", dataUrl))
            })
        }
        // 图片加载失败此前被 continue 静默跳过，AI 只看到文字，会以为是自己没看懂图。
        // 明确告知 AI 哪些图片没加载成功，让它能自我纠正。
        if (failedImages.isNotEmpty()) {
            arr.put(JSONObject().apply {
                put("type", "text")
                put("text", "[提示] 以下图片加载失败，未包含在本次输入中：" +
                    failedImages.joinToString(", ") + "。请告知用户图片无法读取，不要假装看到了图片内容。")
            })
        }

        return JSONObject().apply {
            put("role", "user")
            put("content", arr)
        }
    }

    fun screenshotDir(context: android.content.Context): File {
        // 用 outputDir 而非直接 File(SDCARD_PATH, ...)：无存储权限时自动回退到 app 私有目录
        return AndroidPaths.screenshotsDir(context)
    }

    fun newScreenshotPath(context: android.content.Context): String {
        val ts = DateFormats.formatFileTs()
        return File(screenshotDir(context), "screenshot_$ts.png").absolutePath
    }
}