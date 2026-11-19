package net.xinkong.furagent.tools

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.shared.util.formatFileSize
import net.xinkong.furagent.system.MediaSessionListenerService
import net.xinkong.furagent.system.ShizukuHelper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.*

object MediaTools {

    val TOOLS = setOf("screenshot", "view_image", "media_session")

    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String = when (name) {
        "screenshot" -> doScreenshot(context)
        "view_image" -> doViewImage(args)
        "media_session" -> doMediaSession(args, context)
        else -> "未实现的媒体工具：$name"
    }

    private suspend fun doScreenshot(context: Context): String {
        if (!ShizukuHelper.isAvailable()) return "失败：Shizuku 服务未运行"
        if (!ShizukuHelper.hasPermission()) return "失败：未获得 Shizuku 权限"
        return withContext(Dispatchers.IO) {
            try {
                val path = VisionHelper.newScreenshotPath(context)
                val result = ShizukuHelper.executeCommand("screencap -p \"$path\"", timeoutSeconds = 15)
                val ok = File(path).exists() && File(path).length() > 0
                if (!ok) return@withContext "截图失败：${result.take(200)}"
                VisionHelper.pushPendingImage(path)
                "已截图并附加到下一轮上下文：$path"
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "截图异常：${e.javaClass.simpleName}: ${e.message}"
                )
                "截图异常：${e.message}"
            }
        }
    }

    private fun doViewImage(args: JSONObject): String {
        val path = normalizeAlias(args.optString("path", ""))
        if (path.isBlank()) return "失败：未提供图片路径"
        val file = File(path)
        if (!file.exists()) return "失败：图片不存在 $path"
        if (!file.isFile) return "失败：不是文件 $path"
        val ext = file.extension.lowercase(Locale.ROOT)
        // 对齐桌面端：支持 jpg/jpeg/png/gif/webp/bmp
        if (ext !in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")) {
            return "失败：不支持的图片格式 .$ext（支持 jpg/jpeg/png/gif/webp/bmp）"
        }
        val size = file.length()
        // 与桌面端 view_image 上限对齐（DesktopTools.MAX_IMAGE_BYTES = 5MB），
        // 同一张图不该两端一个能看一个被拒。
        if (size > 5 * 1024 * 1024) {
            return "失败：图片过大（${formatFileSize(size)}），上限 ${formatFileSize(5 * 1024 * 1024)}。可先压缩或裁剪。"
        }
        VisionHelper.pushPendingImage(path)
        return "已加载图片并附加到下一轮上下文：$path（${formatFileSize(size)}）"
    }

    // media_session

    private fun doMediaSession(args: JSONObject, context: Context): String {
        val op = args.optString("op", "").lowercase()
        if (op.isBlank()) return "失败：未提供 op"
        if (!hasNotificationListenerAccess(context)) {
            return "失败：缺少「通知使用权」，无法读取媒体会话。" +
                    "请在系统设置 → 通知 → 通知使用权 中开启 FurAgent（或 设备的 设置 → 应用管理 → 特殊权限 → 通知使用权）。"
        }

        return when (op) {
            "status" -> mediaStatus(context)
            "now" -> mediaNow(context, args)
            "play" -> mediaControl(context, args, "play")
            "pause" -> mediaControl(context, args, "pause")
            "toggle" -> mediaControl(context, args, "toggle")
            "next" -> mediaControl(context, args, "next")
            "prev", "previous" -> mediaControl(context, args, "prev")
            "stop" -> mediaControl(context, args, "stop")
            "seek" -> mediaSeek(context, args)
            else -> "失败：op 只能是 status / now / play / pause / toggle / next / prev / stop / seek"
        }
    }

    fun hasNotificationListenerAccess(context: Context): Boolean {
        return try {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val component = ComponentName(context, MediaSessionListenerService::class.java)
            flat.split(":").any {
                try {
                    ComponentName.unflattenFromString(it) == component
                } catch (_: Exception) { false }
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "MEDIA",
                "读取通知使用权状态失败：${e.javaClass.simpleName}: ${e.message}"
            )
            false
        }
    }

    private fun getControllers(context: Context): List<MediaController> {
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return emptyList()
            val component = ComponentName(context, MediaSessionListenerService::class.java)
            msm.getActiveSessions(component)
        } catch (e: SecurityException) {
            AgentLogger.log("MEDIA", "getActiveSessions 权限被拒：${e.message}")
            emptyList()
        } catch (e: Exception) {
            AgentLogger.log("MEDIA", "getActiveSessions 异常：${e.message}")
            emptyList()
        }
    }

    private fun pickController(
        controllers: List<MediaController>, target: String?
    ): MediaController? {
        if (controllers.isEmpty()) return null
        if (target.isNullOrBlank()) {
            return controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.first()
        }
        return controllers.firstOrNull { it.packageName == target }
            ?: controllers.firstOrNull { it.packageName.contains(target, ignoreCase = true) }
    }

    private fun stateText(state: Int): String = when (state) {
        PlaybackState.STATE_NONE -> "无"
        PlaybackState.STATE_STOPPED -> "已停止"
        PlaybackState.STATE_PAUSED -> "暂停"
        PlaybackState.STATE_PLAYING -> "播放中"
        PlaybackState.STATE_FAST_FORWARDING -> "快进"
        PlaybackState.STATE_REWINDING -> "快退"
        PlaybackState.STATE_BUFFERING -> "缓冲中"
        PlaybackState.STATE_ERROR -> "错误"
        PlaybackState.STATE_CONNECTING -> "连接中"
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "跳到上一首"
        PlaybackState.STATE_SKIPPING_TO_NEXT -> "跳到下一首"
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> "跳到队列项"
        else -> "未知($state)"
    }

    private fun appLabel(context: Context, pkg: String): String {
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { pkg }
    }

    private fun fmtMillis(ms: Long): String {
        if (ms <= 0) return "-"
        val total = ms / 1000
        val m = total / 60
        val s = total % 60
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun readMetadata(controller: MediaController): Map<String, String> {
        val md = controller.metadata ?: return emptyMap()
        val out = mutableMapOf<String, String>()
        md.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { out["title"] = it }
        md.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { out["artist"] = it }
        md.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }?.let { out["album"] = it }
        md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }?.let { out["album_artist"] = it }
        val duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
        if (duration > 0) out["duration_ms"] = duration.toString()
        return out
    }

    private fun controllerToJson(context: Context, controller: MediaController): JSONObject {
        val md = readMetadata(controller)
        val pb = controller.playbackState
        return JSONObject().apply {
            put("package", controller.packageName)
            put("app", appLabel(context, controller.packageName))
            put("state", stateText(pb?.state ?: PlaybackState.STATE_NONE))
            put("state_code", pb?.state ?: PlaybackState.STATE_NONE)
            put("position_ms", pb?.position ?: 0L)
            md["title"]?.let { put("title", it) }
            md["artist"]?.let { put("artist", it) }
            md["album"]?.let { put("album", it) }
            md["album_artist"]?.let { put("album_artist", it) }
            md["duration_ms"]?.let { put("duration_ms", it.toLong()) }
        }
    }

    private fun mediaStatus(context: Context): String {
        val controllers = getControllers(context)
        if (controllers.isEmpty()) return "当前没有活跃的媒体会话"

        val sb = StringBuilder("活跃媒体会话共 ${controllers.size} 个：\n\n")
        controllers.forEachIndexed { i, c ->
            val j = controllerToJson(context, c)
            sb.append("${i + 1}. ${j.optString("app")}（${j.optString("package")}）\n")
            sb.append("   状态：${j.optString("state")}\n")
            j.optString("title").takeIf { it.isNotBlank() }?.let { sb.append("   标题：$it\n") }
            j.optString("artist").takeIf { it.isNotBlank() }?.let { sb.append("   艺术家：$it\n") }
            j.optString("album").takeIf { it.isNotBlank() }?.let { sb.append("   专辑：$it\n") }
            sb.append("\n")
        }
        sb.append("用 now / play / pause / toggle / next / prev / stop / seek 控制，target 参数可指定包名（不填自动选当前播放中的）")
        return sb.toString().trim()
    }

    private fun mediaNow(context: Context, args: JSONObject): String {
        val controllers = getControllers(context)
        if (controllers.isEmpty()) return "当前没有活跃的媒体会话"
        val target = args.optString("target", "").trim().takeIf { it.isNotBlank() }
        val controller = pickController(controllers, target)
            ?: return "未找到目标媒体会话${if (target != null) "：$target" else ""}"

        val j = controllerToJson(context, controller)
        val sb = StringBuilder()
        sb.append("来源：").append(j.optString("app"))
            .append("（").append(j.optString("package")).append("）\n")
        sb.append("状态：").append(j.optString("state")).append("\n")
        j.optString("title").takeIf { it.isNotBlank() }?.let { sb.append("标题：$it\n") }
        j.optString("artist").takeIf { it.isNotBlank() }?.let { sb.append("艺术家：$it\n") }
        j.optString("album").takeIf { it.isNotBlank() }?.let { sb.append("专辑：$it\n") }

        val duration = j.optLong("duration_ms", 0L)
        val position = j.optLong("position_ms", 0L)
        if (duration > 0) {
            sb.append("时长：").append(fmtMillis(duration)).append("\n")
            sb.append("进度：").append(fmtMillis(position)).append("（")
                .append((position.toDouble() / duration * 100).toInt()).append("%）\n")
        }

        if (args.optBoolean("include_art", false)) {
            val b64 = readAlbumArtBase64(controller)
            if (b64 != null) {
                sb.append("\n封面 base64（JPEG）：\n").append(b64)
            } else {
                sb.append("\n（无封面数据）\n")
            }
        }
        return sb.toString().trim()
    }

    private fun readAlbumArtBase64(controller: MediaController): String? {
        val md = controller.metadata ?: return null
        val bmp: Bitmap = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            var quality = 70
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            while (baos.size() > 500_000 && quality > 30) {
                baos.reset()
                quality -= 15
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            }
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            AgentLogger.log(
                "MEDIA",
                "读取封面图失败：${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private fun mediaControl(context: Context, args: JSONObject, action: String): String {
        val controllers = getControllers(context)
        if (controllers.isEmpty()) return "失败：当前没有活跃的媒体会话"
        val target = args.optString("target", "").trim().takeIf { it.isNotBlank() }
        val controller = pickController(controllers, target)
            ?: return "失败：未找到目标媒体会话${if (target != null) "：$target" else ""}"

        val tc = controller.transportControls
        return try {
            when (action) {
                "play" -> tc.play()
                "pause" -> tc.pause()
                "toggle" -> {
                    val st = controller.playbackState?.state ?: PlaybackState.STATE_NONE
                    if (st == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
                }
                "next" -> tc.skipToNext()
                "prev" -> tc.skipToPrevious()
                "stop" -> tc.stop()
            }
            val app = appLabel(context, controller.packageName)
            "已对「$app」执行：$action"
        } catch (e: Exception) {
            AgentLogger.log(
                "MEDIA",
                "媒体控制 $action 失败（${controller.packageName}）：${e.javaClass.simpleName}: ${e.message}"
            )
            "失败：${e.message}"
        }
    }

    private fun mediaSeek(context: Context, args: JSONObject): String {
        val controllers = getControllers(context)
        if (controllers.isEmpty()) return "失败：当前没有活跃的媒体会话"
        val target = args.optString("target", "").trim().takeIf { it.isNotBlank() }
        val controller = pickController(controllers, target)
            ?: return "失败：未找到目标媒体会话${if (target != null) "：$target" else ""}"

        val positionSec = args.optDouble("position_seconds", -1.0)
        if (positionSec < 0) return "失败：seek 需要 position_seconds"
        val positionMs = (positionSec * 1000).toLong()

        return try {
            controller.transportControls.seekTo(positionMs)
            val app = appLabel(context, controller.packageName)
            "已对「$app」跳转到：${fmtMillis(positionMs)}"
        } catch (e: Exception) {
            AgentLogger.log(
                "MEDIA",
                "媒体跳转失败（${controller.packageName}）：${e.javaClass.simpleName}: ${e.message}"
            )
            "失败：${e.message}"
        }
    }
}