package net.xinkong.furagent.shared.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.shared.tools.ToolLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 直连文件传输（双端共用）。
 *
 * 不经过电脑中转，两台设备直接 HTTP 传文件。
 * 依赖对方设备的 HTTP 文件服务器（AndroidHttpFileServer / HttpFileServer）。
 */
object DirectTransfer {

    /**
     * 连接超时 15 秒。
     * readTimeout = 300 秒（防止对方设备卡死导致永久挂起，同时给大文件慢链路留余量），
     * writeTimeout = 0（上传大文件不超时，由调用方控制）。
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 测试连通性。对方返回 "ok" 视为在线。 */
    suspend fun ping(device: DirectDevice): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "http://${device.host}:${device.port}/ping?token=${encode(device.token)}"
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful && (resp.body.string().trim() == "ok")
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "DIRECT",
                "ping ${device.host}:${device.port} 失败：${e.describe}"
            )
            false
        }
    }

    /**
     * 用短码配对，从对端换回真 token。
     *
     * @return Pair(成功, token 或错误信息)
     */
    suspend fun pair(host: String, port: Int, code: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val c = code.trim().uppercase()
            if (c.isBlank()) return@withContext false to "短码为空"
            try {
                val url = "http://$host:$port/pair?code=${encode(c)}"
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body.string().trim()
                    if (!resp.isSuccessful) {
                        return@withContext false to "配对失败：HTTP ${resp.code}${if (body.isBlank()) "" else "（$body）"}"
                    }
                    val token = try {
                        JSONObject(body).optString("token", "")
                    } catch (_: Exception) { "" }
                    if (token.isBlank()) {
                        return@withContext false to "配对失败：对端返回不含 token"
                    }
                    true to token
                }
            } catch (e: Exception) {
                ToolLogger.log(
                    "DIRECT",
                    "pair $host:$port 失败：${e.describe}"
                )
                false to "配对失败：${e.message}"
            }
        }

    /**
     * 上传本地文件到对方（落在对方 receiveDir，文件名沿用 localFile.name 或 remoteName）。
     * @param remoteName 可选，指定对方接收后的文件名；为空则用 localFile.name
     */
    suspend fun upload(
        device: DirectDevice,
        localFile: File,
        remoteName: String = ""
    ): Pair<Boolean, String> {
        if (!localFile.exists() || !localFile.isFile) {
            return false to "本地文件不存在：${localFile.absolutePath}"
        }
        return uploadStream(
            device = device,
            name = remoteName.ifBlank { localFile.name },
            contentLength = localFile.length(),
            openStream = { localFile.inputStream() }
        )
    }

    /**
     * 直接从输入流上传，不要求本地已有文件。
     *
     * 手机端 SAF 选中的文件（content://）走这里，边读边传，
     * 不再先整份复制到暂存目录——几 GB 文件省一倍空间、省一半时间。
     *
     * @param contentLength 已知字节数；<=0 时退化为 chunked 上传（两端服务端都支持）
     */
    suspend fun uploadStream(
        device: DirectDevice,
        name: String,
        contentLength: Long,
        openStream: () -> java.io.InputStream?,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val url = "http://${device.host}:${device.port}/upload" +
                    "?token=${encode(device.token)}" +
                    "&path=${encode(name)}"
            val body = StreamRequestBody(contentLength, openStream, onProgress)
            val req = Request.Builder().url(url).post(body).build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                if (resp.isSuccessful) {
                    val sizeText = if (contentLength > 0) formatFileSize(contentLength) else "大小未知"
                    true to "已发送到 ${device.name.ifBlank { device.host }}：$name（$sizeText）"
                } else {
                    false to "HTTP ${resp.code}：${text.take(200)}"
                }
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "DIRECT",
                "上传到 ${device.host}:${device.port} 失败：${e.describe}"
            )
            false to "上传失败：${e.describe}"
        }
    }

    /**
     * 从对方下载文件。
     * @param remotePath 远端文件名（自动在对方 receiveDir 里找），或绝对路径（以 / 开头）
     */
    suspend fun download(
        device: DirectDevice,
        remotePath: String,
        saveFile: File
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val url = "http://${device.host}:${device.port}/download" +
                    "?token=${encode(device.token)}" +
                    "&path=${encode(remotePath)}"
            val req = Request.Builder().url(url).get().build()
            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) {
                val text = resp.use { it.body.string() }
                return@withContext false to "HTTP ${resp.code}：${text.take(200)}"
            }
            saveFile.parentFile?.mkdirs()
            val tmp = File(saveFile.parentFile, saveFile.name + ".part")
            try {
                val expected = resp.body.contentLength()
                var written = 0L
                resp.use {
                    // okhttp 5.x：body 是 non-null，无需 ?: 兜底
                    it.body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                written += n
                            }
                        }
                    }
                }
                // 服务端声明了长度却没写满 → 连接被截断，落盘的是坏文件
                if (expected > 0 && written != expected) {
                    tmp.delete()
                    return@withContext false to "下载不完整：期望 $expected 字节，实收 $written 字节"
                }
            } catch (e: Exception) {
                try { tmp.delete() } catch (_: Exception) {}
                throw e
            }
            if (!tmp.renameTo(saveFile)) {
                // 流式拷贝，避免大文件 readBytes() OOM
                tmp.inputStream().use { src ->
                    saveFile.outputStream().use { out -> src.copyTo(out, 128 * 1024) }
                }
                tmp.delete()
            }
            val size = saveFile.length()
            true to "已从 ${device.name.ifBlank { device.host }} 接收：${saveFile.name}（${formatFileSize(size)}）"
        } catch (e: Exception) {
            ToolLogger.log(
                "DIRECT",
                "从 ${device.host}:${device.port} 下载失败：${e.describe}"
            )
            false to "下载失败：${e.message}"
        }
    }

    /** 请求对方删除远端文件。 */
    suspend fun delete(
        device: DirectDevice,
        remotePath: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val url = "http://${device.host}:${device.port}/delete" +
                    "?token=${encode(device.token)}" +
                    "&path=${encode(remotePath)}"
            val body = "".toRequestBody("text/plain".toMediaType())
            val req = Request.Builder().url(url).post(body).build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                if (resp.isSuccessful) true to "已删除对方文件：$remotePath"
                else false to "HTTP ${resp.code}：${text.take(200)}"
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "DIRECT",
                "删除对方文件失败：${e.describe}"
            )
            false to "删除失败：${e.message}"
        }
    }
}