package net.xinkong.furagent.shared.media

import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.util.JsonFile
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * DeepSeek 云端媒体能力：ASR（语音识别）/ TTS（语音合成）/ OCR（文档图片识别）三合一。
 *
 * 设计要点（避免冗余）：
 *  - 三项能力共用一个 API Key 与一个配置文件 {root}/cloudmedia.json，不各建一套设置；
 *  - 三个端点由 baseUrl + /tools/<op> 拼出，默认 DeepSeek 官方，可改自建兼容网关；
 *  - apiKey 用 [SecretCodec] 混淆落盘，与 embedding / 脚本配置保持一致；
 *  - 关掉 enabled 时所有方法直接返回失败，不发任何网络请求（零副作用）。
 *
 * 端点与字段来自官方文档（api-docs.deepseek.com/zh-cn/guides/{asr,tts,ocr}）：
 *  - POST /v1/tools/asr   multipart: file（16bit PCM WAV / Ogg Opus，≤8MiB，≤120s）
 *  - POST /v1/tools/tts   json: text, voice_id(stella|tide), format(wav|pcm), filter_markdown
 *  - POST /v1/tools/ocr   multipart: file, purpose(text_recognition|rich_layout_recognition)
 */
data class CloudMediaConfig(
    val enabled: Boolean = false,
    /** 明文 API Key（落盘混淆）。custom provider 可不用（模板里自己带鉴权）。 */
    val apiKey: String = "",
    /** API 基址，DeepSeek/OpenAI 预设用；custom 用 [ttsUrl] 完整地址。 */
    val baseUrl: String = DEFAULT_BASE_URL,
    /** TTS 音色：DeepSeek 为 stella/tide；OpenAI/custom 可填任意值（模板 {{voice}}）。 */
    val voice: String = VOICE_STELLA,
    /**
     * TTS 适配方式（FurAgent 是通用 agent，不绑死任何一家）：
     *  - deepseek：POST {baseUrl}/tools/tts（默认）
     *  - openai：POST {baseUrl}/audio/speech
     *  - custom：完全由 JSON 模板驱动，AI 填一段 JSON 就能接任意服务（含 GPT-SoVITS Gradio）
     */
    val ttsProvider: String = PROVIDER_DEEPSEEK,
    /** openai 预设的 model 名。 */
    val ttsModel: String = "",

    // ===== custom provider：JSON 模板驱动，Java/OkHttp 执行，不走 Python =====
    /** 完整请求 URL（custom 用），如 http://localhost:9872/run/predict 或 https://api.xxx/tts。 */
    val ttsUrl: String = "",
    /** HTTP 方法：POST / GET（默认 POST）。 */
    val ttsMethod: String = "POST",
    /** 请求头 JSON 字符串，如 {"Authorization":"Bearer xxx","Content-Type":"application/json"}。 */
    val ttsHeaders: String = "",
    /**
     * 请求体 JSON 模板字符串，占位符 {{text}} / {{voice}} / {{format}} / {{apiKey}} 会被替换。
     * 例（GPT-SoVITS Gradio）：{"data":["{{text}}","中文","中文",0,0.7,0.7,0,0.3,1,""],"fn_index":0}
     * 为空则 GET 无 body / POST 发空 body。
     */
    val ttsBody: String = "",
    /**
     * 响应里音频字段路径（点分，支持数组下标），如 data.0 / audio / result.url。
     * 留空 = 响应体就是裸音频字节。
     */
    val ttsAudioField: String = "",
    /** ttsAudioField 的编码：raw（裸字节/URL 下载）| base64。默认 base64（JSON 字段常见）。 */
    val ttsAudioEncoding: String = ENCODING_BASE64,
    /**
     * TTS 播放音量 0..1（只影响本地播放，不进合成参数/缓存指纹）。
     * 默认 0.6：桌面端绝不再把 MASTER_GAIN 拉到 maximum（会削波+爆音），
     * 1.0 也只映射为 0dB 原始音量，不会再放大超过源文件。
     */
    val ttsVolume: Float = DEFAULT_TTS_VOLUME,

    /**
     * ASR 独立配置。旧配置文件没有该字段时默认 deepseek，升级前后行为一致。
     */
    val asr: MediaCapabilityConfig = MediaCapabilityConfig(),
    /** OCR 独立配置。 */
    val ocr: MediaCapabilityConfig = MediaCapabilityConfig()
) {
    val usable: Boolean
        get() = enabled && when (ttsProvider) {
            PROVIDER_CUSTOM -> ttsUrl.isNotBlank()
            else -> apiKey.isNotBlank() && baseUrl.isNotBlank()
        }

    fun sanitized(): CloudMediaConfig = copy(
        apiKey = apiKey.trim(),
        baseUrl = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL },
        voice = voice.trim().ifBlank { VOICE_STELLA },
        ttsProvider = ttsProvider.trim().lowercase().ifBlank { PROVIDER_DEEPSEEK },
        ttsModel = ttsModel.trim(),
        ttsUrl = ttsUrl.trim(),
        ttsMethod = ttsMethod.trim().uppercase().ifBlank { "POST" },
        ttsHeaders = ttsHeaders.trim(),
        ttsBody = ttsBody.trim(),
        ttsAudioField = ttsAudioField.trim(),
        ttsAudioEncoding = ttsAudioEncoding.trim().lowercase().ifBlank { ENCODING_BASE64 },
        ttsVolume = if (ttsVolume.isNaN()) DEFAULT_TTS_VOLUME else ttsVolume.coerceIn(0f, 1f),
        asr = asr.sanitized(),
        ocr = ocr.sanitized()
    )

    /** DeepSeek 风格端点：baseUrl + /tools/<op>。 */
    fun endpoint(op: String): String {
        val b = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
        val root = if (b.endsWith("/tools")) b else "$b/tools"
        return "$root/$op"
    }

    /** 能力级 Key：优先用该能力专用 Key，留空才继承全局。 */
    fun effectiveKey(cap: MediaCapabilityConfig?): String =
        cap?.apiKey?.takeIf { it.isNotBlank() } ?: apiKey

    /** 能力级端点基址：优先用该能力专用 baseUrl，留空才继承全局。 */
    fun effectiveEndpoint(op: String, cap: MediaCapabilityConfig?): String {
        val chosen = cap?.baseUrl?.takeIf { it.isNotBlank() } ?: baseUrl
        val b = chosen.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
        val root = if (b.endsWith("/tools")) b else "$b/tools"
        return "$root/$op"
    }

    /** OpenAI 兼容 TTS 端点：baseUrl + /audio/speech。 */
    fun ttsEndpoint(): String {
        val b = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
        return if (b.endsWith("/audio/speech")) b else "$b/audio/speech"
    }

    /** 脱敏展示：只留尾 4 位；给 AI / UI 都用这个，绝不回显原文。 */
    fun redacted(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("apiKey", if (apiKey.isBlank()) "" else "****${apiKey.takeLast(4)}")
        put("baseUrl", baseUrl)
        put("voice", voice)
        put("ttsProvider", ttsProvider)
        put("ttsModel", ttsModel)
        put("ttsUrl", ttsUrl)
        put("ttsMethod", ttsMethod)
        put("ttsHeaders", ttsHeaders)
        put("ttsBody", ttsBody)
        put("ttsAudioField", ttsAudioField)
        put("ttsAudioEncoding", ttsAudioEncoding)
        put("ttsVolume", ttsVolume)
        put("asr", asr.toJson().apply {
            put("apiKey", if (asr.apiKey.isBlank()) "" else "****${asr.apiKey.takeLast(4)}")
        })
        put("ocr", ocr.toJson().apply {
            put("apiKey", if (ocr.apiKey.isBlank()) "" else "****${ocr.apiKey.takeLast(4)}")
        })
        put("usable", usable)
    }

    /**
     * TTS 顶层旧字段 → 统一能力模型。UI 用同一套表单编辑三个能力，
     * 存储层保留 ttsXxx 字段以兼容旧配置与既有调用方。
     */
    fun ttsCapability(): MediaCapabilityConfig = MediaCapabilityConfig(
        enabled = true,
        provider = ttsProvider,
        apiKey = apiKey,
        baseUrl = baseUrl,
        url = ttsUrl,
        method = ttsMethod,
        headers = ttsHeaders,
        body = ttsBody,
        resultField = ttsAudioField,
        encoding = ttsAudioEncoding
    )

    /** 统一能力模型 → TTS 顶层旧字段。 */
    fun withTtsCapability(c: MediaCapabilityConfig): CloudMediaConfig = copy(
        apiKey = c.apiKey.ifBlank { apiKey },
        baseUrl = c.baseUrl.ifBlank { baseUrl },
        ttsProvider = c.provider,
        ttsUrl = c.url,
        ttsMethod = c.method,
        ttsHeaders = c.headers,
        ttsBody = c.body,
        ttsAudioField = c.resultField,
        ttsAudioEncoding = c.encoding
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"
        const val VOICE_STELLA = "stella"
        const val VOICE_TIDE = "tide"
        const val PROVIDER_DEEPSEEK = "deepseek"
        const val PROVIDER_OPENAI = "openai"
        const val PROVIDER_CUSTOM = "custom"
        const val ENCODING_BASE64 = "base64"
        const val ENCODING_RAW = "raw"
        const val DEFAULT_TTS_VOLUME = 0.6f
        val TTS_PROVIDERS = listOf(PROVIDER_DEEPSEEK, PROVIDER_OPENAI, PROVIDER_CUSTOM)

        /**
         * 归一化音量 → FloatControl MASTER_GAIN 的 dB 值。
         *
         * 关键：绝不再用 vc.maximum（硬件增益上限，通常 +6dB，会削波爆音）。
         * 映射规则：1.0 → 0dB（原始音量，不放大）；低于 1.0 按感知曲线衰减到 minimum。
         * 这样即使 volume=1.0 也只是源文件原声，耳朵不会炸。
         */
        fun gainDb(volume: Float, minimumDb: Float): Float {
            val v = if (volume.isNaN()) DEFAULT_TTS_VOLUME else volume.coerceIn(0f, 1f)
            val db = if (v >= 1f) 0f else {
                // 0..1 映射到 minimumDb..0，曲线偏线性：0.5 → 约半程衰减
                (minimumDb * (1f - v)).coerceAtMost(0f)
            }
            return db.coerceIn(minimumDb.coerceAtMost(0f), 0f)
        }
    }
}

object CloudMediaConfigStore {
    private const val NAME = "cloudmedia.json"

    fun file(root: File): File = File(root, NAME)

    private fun loadCapability(o: JSONObject?, key: String): MediaCapabilityConfig =
        MediaCapabilityConfig.fromJson(o).copy(
            apiKey = SecretCodec.decryptOrNull(o?.optString(key, "") ?: "") ?: ""
        )

    private fun capabilityJson(c: MediaCapabilityConfig): JSONObject =
        c.copy(apiKey = SecretCodec.obfuscate(c.apiKey)).toJson()

    fun load(root: File): CloudMediaConfig {
        val f = file(root)
        if (!f.isFile) return CloudMediaConfig()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            CloudMediaConfig(
                enabled = o.optBoolean("enabled", false),
                apiKey = SecretCodec.decryptOrNull(o.optString("apiKey", "")) ?: "",
                baseUrl = o.optString("baseUrl", CloudMediaConfig.DEFAULT_BASE_URL),
                voice = o.optString("voice", CloudMediaConfig.VOICE_STELLA),
                ttsProvider = o.optString("ttsProvider", CloudMediaConfig.PROVIDER_DEEPSEEK),
                ttsModel = o.optString("ttsModel", ""),
                ttsUrl = o.optString("ttsUrl", ""),
                ttsMethod = o.optString("ttsMethod", "POST"),
                ttsHeaders = o.optString("ttsHeaders", ""),
                ttsBody = o.optString("ttsBody", ""),
                ttsAudioField = o.optString("ttsAudioField", ""),
                ttsAudioEncoding = o.optString("ttsAudioEncoding", CloudMediaConfig.ENCODING_BASE64),
                ttsVolume = o.optDouble("ttsVolume", CloudMediaConfig.DEFAULT_TTS_VOLUME.toDouble()).toFloat(),
                asr = loadCapability(o.optJSONObject("asr"), "apiKey"),
                ocr = loadCapability(o.optJSONObject("ocr"), "apiKey")
            ).sanitized()
        } catch (_: Exception) {
            CloudMediaConfig()
        }
    }

    fun save(root: File, cfg: CloudMediaConfig) {
        val clean = cfg.sanitized()
        val json = JSONObject().apply {
            put("enabled", clean.enabled)
            put("apiKey", SecretCodec.obfuscate(clean.apiKey))
            put("baseUrl", clean.baseUrl)
            put("voice", clean.voice)
            put("ttsProvider", clean.ttsProvider)
            put("ttsModel", clean.ttsModel)
            put("ttsUrl", clean.ttsUrl)
            put("ttsMethod", clean.ttsMethod)
            put("ttsHeaders", clean.ttsHeaders)
            put("ttsBody", clean.ttsBody)
            put("ttsAudioField", clean.ttsAudioField)
            put("ttsAudioEncoding", clean.ttsAudioEncoding)
            put("ttsVolume", clean.ttsVolume.toDouble())
            put("asr", capabilityJson(clean.asr))
            put("ocr", capabilityJson(clean.ocr))
        }
        val f = file(root)
        JsonFile.atomicWrite(f, json.toString())
        // 回读校验：静默写失败必须当场暴露，否则用户以为开了其实没开。
        val back = load(root)
        if (back.enabled != clean.enabled || back.apiKey != clean.apiKey) {
            error("cloud media config write verification failed")
        }
    }
}

/** 单个能力调用结果。ok=false 时 message 是可直接展示给用户的原因。 */
data class CloudMediaResult(
    val ok: Boolean,
    val message: String = "",
    /** ASR 转写文本 / OCR 识别文本 / TTS 音频字节。 */
    val text: String = "",
    val audio: ByteArray = ByteArray(0),
    val pages: Int = 0
)

object CloudMediaClient {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS) // OCR 最长 180s
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 按能力校验配置。custom provider 自带鉴权（写在 headers/body 里），
     * 因此不要求全局 apiKey——这是填了自定义 TTS 却把 ASR 也弄坏的根因。
     */
    private fun cfgError(cfg: CloudMediaConfig, cap: MediaCapabilityConfig? = null): CloudMediaResult? = when {
        !cfg.enabled -> CloudMediaResult(false, Localization.t("cloud_media.disabled"))
        cap != null && !cap.enabled -> CloudMediaResult(false, Localization.t("cloud_media.disabled"))
        cap != null && cap.provider == CloudMediaConfig.PROVIDER_CUSTOM -> null
        cfg.effectiveKey(cap).isBlank() -> CloudMediaResult(false, Localization.t("cloud_media.no_api_key"))
        else -> null
    }

    /** ASR：把 WAV / Ogg Opus 文件转写成文字。 */
    fun asr(cfg: CloudMediaConfig, audioFile: File): CloudMediaResult {
        cfgError(cfg, cfg.asr)?.let { return it }
        if (!audioFile.isFile) return CloudMediaResult(false, Localization.t("cloud_media.file_not_found", audioFile.name))
        if (cfg.asr.provider == CloudMediaConfig.PROVIDER_CUSTOM) return asrCustom(cfg, audioFile)
        if (cfg.asr.provider == CloudMediaConfig.PROVIDER_OPENAI) {
            return CloudMediaResult(false, "OpenAI preset supports TTS only. Use custom provider for ASR.")
        }
        if (audioFile.length() > 8L * 1024 * 1024) {
            return CloudMediaResult(false, Localization.t("cloud_media.asr_too_large"))
        }
        return try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file", audioFile.name,
                    audioFile.asRequestBody("application/octet-stream".toMediaType())
                ).build()
            val req = Request.Builder()
                .url(cfg.effectiveEndpoint("asr", cfg.asr))
                .header("Authorization", "Bearer ${cfg.effectiveKey(cfg.asr)}")
                .post(body).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return CloudMediaResult(false, httpError(resp.code, raw))
                val o = JSONObject(raw)
                CloudMediaResult(true, text = o.optString("text", ""))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /**
     * TTS：把文字合成语音。三套适配：
     *  - deepseek / openai：内置 HTTP 协议预设
     *  - custom：JSON 模板驱动（[ttsCustom]），AI 填一段 JSON 即可接任意服务，Java 执行不走脚本
     */
    fun tts(cfg: CloudMediaConfig, text: String, voice: String = cfg.voice, format: String = "wav"): CloudMediaResult {
        if (text.isBlank()) return CloudMediaResult(false, Localization.t("cloud_media.empty_text"))
        if (text.length > 10_000) return CloudMediaResult(false, Localization.t("cloud_media.tts_too_long"))
        if (cfg.ttsProvider == CloudMediaConfig.PROVIDER_CUSTOM) return ttsCustom(cfg, text, voice, format)
        cfgError(cfg)?.let { return it }
        val fmt = if (format == "pcm") "pcm" else "wav"
        return try {
            val (url, json) = when (cfg.ttsProvider) {
                CloudMediaConfig.PROVIDER_OPENAI -> {
                    val body = JSONObject().apply {
                        put("model", cfg.ttsModel.ifBlank { "tts-1" })
                        put("input", text)
                        put("voice", voice)
                        put("response_format", fmt)
                    }
                    cfg.ttsEndpoint() to body
                }
                else -> { // deepseek（默认）
                    val v = if (voice == CloudMediaConfig.VOICE_TIDE) CloudMediaConfig.VOICE_TIDE else CloudMediaConfig.VOICE_STELLA
                    val body = JSONObject().apply {
                        put("text", text)
                        put("voice_id", v)
                        put("format", fmt)
                        put("filter_markdown", true)
                    }
                    cfg.endpoint("tts") to body
                }
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    return CloudMediaResult(false, httpError(resp.code, String(bytes, Charsets.UTF_8)))
                }
                // 裸音频 or JSON(base64) 都支持
                val audio = extractAudio(bytes, fmt)
                if (audio.isEmpty()) CloudMediaResult(false, Localization.t("cloud_media.request_failed"))
                else CloudMediaResult(true, audio = audio, message = fmt)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /**
     * custom TTS：完全由 JSON 模板驱动的通用 HTTP 适配。
     *
     * 占位符 {{text}} {{voice}} {{format}} {{apiKey}} 在请求体/URL/Headers 里都会替换，
     * 文本用 JSON 字符串转义（不含两侧引号），所以可直接放进 JSON 模板的 "..." 里。
     * 响应按 ttsAudioField 点路径取值（支持数组下标），按 ttsAudioEncoding 解码。
     */
    private fun ttsCustom(cfg: CloudMediaConfig, text: String, voice: String, format: String): CloudMediaResult {
        if (!cfg.enabled) return CloudMediaResult(false, Localization.t("cloud_media.disabled"))
        if (cfg.ttsUrl.isBlank()) return CloudMediaResult(false, "Custom TTS URL is empty")
        if (text.isBlank()) return CloudMediaResult(false, Localization.t("cloud_media.empty_text"))

        fun fill(t: String): String = t
            .replace("{{text}}", MediaTemplate.jsonEscaped(text))
            .replace("{{voice}}", MediaTemplate.jsonEscaped(voice))
            .replace("{{format}}", format)
            .replace("{{apiKey}}", MediaTemplate.jsonEscaped(cfg.apiKey))

        return try {
            val url = fill(cfg.ttsUrl)
            val builder = Request.Builder().url(url)

            // headers：JSON 字符串，逐项 set
            if (cfg.ttsHeaders.isNotBlank()) {
                val h = JSONObject(fill(cfg.ttsHeaders))
                h.keys().forEach { k -> builder.header(k, h.opt(k)?.toString() ?: "") }
            }

            val body = fill(cfg.ttsBody)
            val method = cfg.ttsMethod.trim().uppercase()
            if (method == "GET") {
                builder.get()
            } else {
                val media = "application/json".toMediaType()
                builder.post(body.toByteArray(Charsets.UTF_8).toRequestBody(media))
            }

            client.newCall(builder.build()).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    return CloudMediaResult(false, httpError(resp.code, String(bytes, Charsets.UTF_8)))
                }
                if (cfg.ttsAudioField.isBlank()) {
                    // 裸音频
                    return if (bytes.isEmpty()) CloudMediaResult(false, Localization.t("cloud_media.request_failed"))
                    else CloudMediaResult(true, audio = bytes, message = "custom:raw")
                }
                // JSON 字段提取
                val o = JSONObject(String(bytes, Charsets.UTF_8))
                val node = MediaTemplate.getByPath(o, cfg.ttsAudioField)
                    ?: return CloudMediaResult(false, "TTS audio field not found: ${cfg.ttsAudioField}")
                val value = node.toString()
                val audio = if (cfg.ttsAudioEncoding == CloudMediaConfig.ENCODING_RAW &&
                    (value.startsWith("http://") || value.startsWith("https://"))) {
                    // raw 且是 URL → 二次下载
                    client.newCall(Request.Builder().url(value).build()).execute().use { dl ->
                        if (!dl.isSuccessful) return CloudMediaResult(false, httpError(dl.code, dl.body?.string().orEmpty()))
                        dl.body?.bytes() ?: ByteArray(0)
                    }
                } else if (cfg.ttsAudioEncoding == CloudMediaConfig.ENCODING_RAW) {
                    value.toByteArray(Charsets.UTF_8)
                } else {
                    java.util.Base64.getDecoder().decode(value)
                }
                if (audio.isEmpty()) CloudMediaResult(false, "TTS audio is empty")
                else CloudMediaResult(true, audio = audio, message = "custom:${cfg.ttsAudioField}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /** 响应体→音频字节：裸音频直接返回；JSON 则尝试 audio/data/url 字段（base64）。 */
    private fun extractAudio(bytes: ByteArray, fmt: String): ByteArray {
        if (bytes.isEmpty()) return bytes
        // WAV/PCM 裸流：头两个字节是 RIFF 或直接是 PCM 数据
        if (bytes.size >= 4 && (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte())) return bytes
        return try {
            val s = String(bytes, Charsets.UTF_8).trim()
            if (!s.startsWith("{")) return bytes // 非 JSON，当裸音频
            val o = JSONObject(s)
            val b64 = o.optString("audio", "").ifBlank { o.optString("data", "") }
            if (b64.isNotBlank()) {
                java.util.Base64.getDecoder().decode(b64)
            } else {
                // url 字段：部分网关返回音频 URL（这里不二次下载，交给调用方用 http_request；留空报错）
                ByteArray(0)
            }
        } catch (_: Exception) {
            bytes // 解析失败当裸音频返回
        }
    }

    /** OCR：识别 PDF / Word / PPT / 图片中的文字，按页返回。 */
    fun ocr(
        cfg: CloudMediaConfig,
        file: File,
        purpose: String = "text_recognition"
    ): CloudMediaResult {
        cfgError(cfg, cfg.ocr)?.let { return it }
        if (!file.isFile) return CloudMediaResult(false, Localization.t("cloud_media.file_not_found", file.name))
        if (cfg.ocr.provider == CloudMediaConfig.PROVIDER_CUSTOM) return ocrCustom(cfg, file)
        if (cfg.ocr.provider == CloudMediaConfig.PROVIDER_OPENAI) {
            return CloudMediaResult(false, "OpenAI preset supports TTS only. Use custom provider for OCR.")
        }
        if (file.length() > 100L * 1024 * 1024) {
            return CloudMediaResult(false, Localization.t("cloud_media.ocr_too_large"))
        }
        val p = if (purpose == "rich_layout_recognition") "rich_layout_recognition" else "text_recognition"
        return try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("purpose", p)
                .addFormDataPart(
                    "file", file.name,
                    file.asRequestBody("application/octet-stream".toMediaType())
                ).build()
            val req = Request.Builder()
                .url(cfg.effectiveEndpoint("ocr", cfg.ocr))
                .header("Authorization", "Bearer ${cfg.effectiveKey(cfg.ocr)}")
                .post(body).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return CloudMediaResult(false, httpError(resp.code, raw))
                val trimmed = raw.trim()
                val o = JSONObject(trimmed)
                if (o.has("error")) {
                    return CloudMediaResult(false, o.getJSONObject("error").optString("message", "OCR failed"))
                }
                val arr = o.optJSONArray("pages")
                val sb = StringBuilder()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val page = arr.getJSONObject(i)
                        if (i > 0) sb.append("\n\n")
                        sb.append("--- Page ").append(page.optInt("index", i) + 1).append(" ---\n")
                        sb.append(page.optString("text", ""))
                    }
                }
                CloudMediaResult(true, text = sb.toString(), pages = o.optInt("page_count", arr?.length() ?: 0))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /**
     * 通用 custom 请求：TTS / ASR / OCR 共用同一套模板语义。
     *
     * 占位符 {{text}} {{voice}} {{format}} {{apiKey}} {{file}} {{filePath}} 在 URL / headers / body 中替换。
     * 设置了 [MediaCapabilityConfig.fileField] 时走 multipart：body JSON 的键值变成普通 form 字段，
     * 文件单独以 fileField 为字段名上传。这样同一个适配器能接 whisper、FunASR、
     * Gradio、自建网关等任意 HTTP 服务。
     */
    private fun customCall(
        cfg: CloudMediaConfig,
        cap: MediaCapabilityConfig,
        vars: Map<String, String>,
        upload: File?
    ): Triple<Boolean, ByteArray, String> {
        if (cap.url.isBlank()) return Triple(false, ByteArray(0), "Custom URL is empty")
        val key = cap.apiKey.ifBlank { cfg.apiKey }
        val allVars = vars + mapOf("apiKey" to key)

        fun fill(t: String): String = MediaTemplate.fill(t, allVars)

        return try {
            val builder = Request.Builder().url(fill(cap.url))
            if (cap.headers.isNotBlank()) {
                val h = JSONObject(fill(cap.headers))
                h.keys().forEach { k -> builder.header(k, h.opt(k)?.toString() ?: "") }
            }
            if (key.isNotBlank() && !cap.headers.contains("Authorization", ignoreCase = true)) {
                builder.header("Authorization", "Bearer $key")
            }

            val bodyTemplate = cap.body.ifBlank { "{}" }
            if (upload != null && cap.fileField.isNotBlank()) {
                val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                val o = JSONObject(fill(bodyTemplate))
                o.keys().forEach { k -> multipart.addFormDataPart(k, o.opt(k)?.toString() ?: "") }
                multipart.addFormDataPart(
                    cap.fileField, upload.name,
                    upload.asRequestBody("application/octet-stream".toMediaType())
                )
                builder.post(multipart.build())
            } else if (cap.method.trim().uppercase() == "GET") {
                builder.get()
            } else {
                builder.post(fill(bodyTemplate).toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
            }

            client.newCall(builder.build()).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    Triple(false, bytes, httpError(resp.code, String(bytes, Charsets.UTF_8)))
                } else Triple(true, bytes, "")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Triple(false, ByteArray(0), t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /** custom ASR：multipart 上传音频，按 resultField 取转写文本。 */
    private fun asrCustom(cfg: CloudMediaConfig, audioFile: File): CloudMediaResult {
        val cap = cfg.asr
        val vars = mapOf(
            "text" to "", "voice" to "", "format" to "",
            "file" to audioFile.name, "filePath" to audioFile.absolutePath
        )
        val (ok, bytes, err) = customCall(cfg, cap, vars, audioFile)
        if (!ok) return CloudMediaResult(false, err)
        return try {
            val text = if (cap.resultField.isBlank()) {
                val s = String(bytes, Charsets.UTF_8).trim()
                try {
                    val o = JSONObject(s)
                    o.optString("text", "").ifBlank { o.optString("result", s) }
                } catch (_: Exception) { s }
            } else {
                val root = JSONObject(String(bytes, Charsets.UTF_8))
                val node = MediaTemplate.getByPath(root, cap.resultField)
                    ?: return CloudMediaResult(false, "ASR result field not found: ${cap.resultField}")
                node.toString()
            }
            CloudMediaResult(true, text = text, message = "custom:${cap.provider}")
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    /** custom OCR：multipart 上传文档，resultField 指向对象/数组时逐页抽取 text。 */
    private fun ocrCustom(cfg: CloudMediaConfig, file: File): CloudMediaResult {
        val cap = cfg.ocr
        val vars = mapOf(
            "text" to "", "voice" to "", "format" to "",
            "file" to file.name, "filePath" to file.absolutePath
        )
        val (ok, bytes, err) = customCall(cfg, cap, vars, file)
        if (!ok) return CloudMediaResult(false, err)
        return try {
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            val node = if (cap.resultField.isBlank()) root
            else MediaTemplate.getByPath(root, cap.resultField)
                ?: return CloudMediaResult(false, "OCR result field not found: ${cap.resultField}")
            val (text, pages) = when (node) {
                is org.json.JSONArray -> {
                    val sb = StringBuilder()
                    for (i in 0 until node.length()) {
                        val page = node.optJSONObject(i)
                        if (i > 0) sb.append("\n\n")
                        if (page != null) {
                            sb.append("--- Page ").append(i + 1).append(" ---\n")
                            sb.append(page.optString("text", ""))
                        } else sb.append(node.optString(i, ""))
                    }
                    sb.toString() to node.length()
                }
                is JSONObject -> node.optString("text", "").ifBlank { node.toString() } to 1
                else -> node.toString() to 1
            }
            CloudMediaResult(true, text = text, pages = pages, message = "custom:${cap.provider}")
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: Localization.t("cloud_media.request_failed"))
        }
    }

    private fun httpError(code: Int, raw: String): String {
        val msg = try {
            JSONObject(raw).optJSONObject("error")?.optString("message")
        } catch (_: Exception) { null }
        return msg?.take(200) ?: "HTTP $code"
    }
}
