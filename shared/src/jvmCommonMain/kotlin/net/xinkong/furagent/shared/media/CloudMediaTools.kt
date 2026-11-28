package net.xinkong.furagent.shared.media

import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject
import java.io.File

/**
 * 云端媒体工具（双端共用）：一个工具覆盖 ASR / TTS / OCR / 配置，避免三个独立工具造成冗余。
 *
 * 给 AI 的一切文本均为英文（项目协议铁律）。错误文案也由 CloudMediaClient 走 i18n，
 * 但工具回执统一转成英文协议，保证 AI 侧语言一致。
 */
object CloudMediaTools {

    const val TOOL_NAME = "cloud_media"

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    val TOOLS = listOf(
        ToolDef(
            name = TOOL_NAME,
            displayName = "Cloud Media",
            description = "Cloud media: ASR, TTS and OCR, each with an independent provider and credentials. op=config reads the full config (API keys masked); op=config_set updates only the fields provided. Each capability has provider 'deepseek' (built-in preset using the shared apiKey/baseUrl) or 'custom' (JSON-template driven HTTP request executed by Java/OkHttp, no Python). TTS also supports provider 'openai'. For custom configure url, method, headers (JSON string), body (JSON template), resultField (dotted path to audio or text in the JSON response; empty = raw response), encoding (base64|raw) and fileField (multipart upload field name used by ASR/OCR). Placeholders in url/headers/body: {{text}} {{voice}} {{format}} {{apiKey}} {{file}} {{filePath}}. op=asr transcribes a local audio file and returns the text; op=ocr reads a local document/image and returns page text; op=tts synthesizes speech and returns a local WAV path. To configure one capability pass capability=tts|asr|ocr together with provider/capEnabled/url/method/headers/body/resultField/encoding/fileField. Shared fields enabled/apiKey/baseUrl/voice/ttsVolume stay at the top level. API keys are stored obfuscated; a masked ****xxxx value keeps the existing key.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["config","config_set","asr","ocr","tts"]},"capability":{"type":"string","enum":["tts","asr","ocr"],"description":"which capability config_set targets"},"path":{"type":"string","description":"local file path for asr/ocr"},"purpose":{"type":"string","enum":["text_recognition","rich_layout_recognition"]},"text":{"type":"string","description":"text to synthesize for tts"},"enabled":{"type":"boolean","description":"global switch for all three capabilities"},"apiKey":{"type":"string","description":"shared key for presets; masked value keeps existing key"},"baseUrl":{"type":"string","description":"shared API base URL for presets"},"voice":{"type":"string","description":"TTS voice id/name"},"ttsVolume":{"type":"number","description":"TTS playback volume 0..1 (0.6 default; 1.0 = original level)"},"capEnabled":{"type":"boolean","description":"capability-level switch for capability=asr|ocr"},"provider":{"type":"string","enum":["deepseek","openai","custom"],"description":"openai applies to TTS only"},"url":{"type":"string","description":"custom full request URL"},"method":{"type":"string","enum":["POST","GET"]},"headers":{"type":"string","description":"custom request headers as a JSON string"},"body":{"type":"string","description":"custom request body JSON template"},"resultField":{"type":"string","description":"dotted path to audio/text in response; empty=raw response"},"encoding":{"type":"string","enum":["base64","raw"]},"fileField":{"type":"string","description":"multipart file field name for ASR/OCR custom"},"ttsProvider":{"type":"string","enum":["deepseek","openai","custom"]},"ttsModel":{"type":"string","description":"model name for openai TTS preset"},"ttsUrl":{"type":"string"},"ttsMethod":{"type":"string","enum":["POST","GET"]},"ttsHeaders":{"type":"string"},"ttsBody":{"type":"string"},"ttsAudioField":{"type":"string"},"ttsAudioEncoding":{"type":"string","enum":["base64","raw"]}},"required":["op"]}"""
        )
    )

    /** 供两端注册：TTS 输出目录由平台注入。 */
    fun execute(name: String, args: JSONObject, dataDir: File, ttsOutDir: File): ToolResult? {
        if (name != TOOL_NAME) return null
        val cfg = CloudMediaConfigStore.load(dataDir)
        return when (args.optString("op", "").trim().lowercase()) {
            "config" -> ToolResult.ok(cfg.redacted().toString(2))
            "config_set" -> {
                // 脱敏值回填保护：配置面板/上一轮 config 回执里的 apiKey 是 ****xxxx，
                // 若把它当真 Key 写盘会毁掉可用配置（SettingsContract 曾踩过同样的坑）。
                val suppliedKey = args.optString("apiKey", "")
                val newKey = if (suppliedKey.isBlank() || suppliedKey.startsWith("****")) {
                    cfg.apiKey
                } else suppliedKey.trim()
                var next = cfg.copy(
                    enabled = if (args.has("enabled")) args.optBoolean("enabled") else cfg.enabled,
                    apiKey = newKey,
                    voice = if (args.has("voice")) args.optString("voice", cfg.voice) else cfg.voice,
                    baseUrl = if (args.has("baseUrl")) args.optString("baseUrl", cfg.baseUrl) else cfg.baseUrl,
                    ttsProvider = if (args.has("ttsProvider")) args.optString("ttsProvider", cfg.ttsProvider) else cfg.ttsProvider,
                    ttsModel = if (args.has("ttsModel")) args.optString("ttsModel", cfg.ttsModel) else cfg.ttsModel,
                    ttsUrl = if (args.has("ttsUrl")) args.optString("ttsUrl", cfg.ttsUrl) else cfg.ttsUrl,
                    ttsMethod = if (args.has("ttsMethod")) args.optString("ttsMethod", cfg.ttsMethod) else cfg.ttsMethod,
                    ttsHeaders = if (args.has("ttsHeaders")) args.optString("ttsHeaders", cfg.ttsHeaders) else cfg.ttsHeaders,
                    ttsBody = if (args.has("ttsBody")) args.optString("ttsBody", cfg.ttsBody) else cfg.ttsBody,
                    ttsAudioField = if (args.has("ttsAudioField")) args.optString("ttsAudioField", cfg.ttsAudioField) else cfg.ttsAudioField,
                    ttsAudioEncoding = if (args.has("ttsAudioEncoding")) args.optString("ttsAudioEncoding", cfg.ttsAudioEncoding) else cfg.ttsAudioEncoding,
                    ttsVolume = if (args.has("ttsVolume")) {
                        args.optDouble("ttsVolume", cfg.ttsVolume.toDouble()).toFloat()
                    } else cfg.ttsVolume
                )

                // 新协议：capability=tts|asr|ocr，三个能力用同一套字段配置。
                val capability = args.optString("capability", "").trim().lowercase()
                if (capability in setOf("tts", "asr", "ocr")) {
                    fun apply(c: MediaCapabilityConfig): MediaCapabilityConfig = c.copy(
                        enabled = if (args.has("capEnabled")) args.optBoolean("capEnabled") else c.enabled,
                        apiKey = if (args.has("apiKey")) args.optString("apiKey", c.apiKey) else c.apiKey,
                        baseUrl = if (args.has("baseUrl")) args.optString("baseUrl", c.baseUrl) else c.baseUrl,
                        provider = if (args.has("provider")) args.optString("provider", c.provider) else c.provider,
                        url = if (args.has("url")) args.optString("url", c.url) else c.url,
                        method = if (args.has("method")) args.optString("method", c.method) else c.method,
                        headers = if (args.has("headers")) args.optString("headers", c.headers) else c.headers,
                        body = if (args.has("body")) args.optString("body", c.body) else c.body,
                        resultField = if (args.has("resultField")) args.optString("resultField", c.resultField) else c.resultField,
                        encoding = if (args.has("encoding")) args.optString("encoding", c.encoding) else c.encoding,
                        fileField = if (args.has("fileField")) args.optString("fileField", c.fileField) else c.fileField
                    )
                    next = when (capability) {
                        "tts" -> next.withTtsCapability(apply(next.ttsCapability()))
                        "asr" -> next.copy(asr = apply(next.asr))
                        "ocr" -> next.copy(ocr = apply(next.ocr))
                        else -> next
                    }
                }
                val clean = next.sanitized()
                try {
                    CloudMediaConfigStore.save(dataDir, clean)
                    ToolResult.ok("Cloud media config updated: ${clean.redacted().toString(2)}")
                } catch (e: Throwable) {
                    ToolResult.fail("Failed to save cloud media config: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            "asr" -> {
                val path = args.optString("path", "").trim()
                if (path.isBlank()) return ToolResult.fail("Missing 'path' (local audio file)")
                val r = CloudMediaClient.asr(cfg, File(path))
                if (!r.ok) ToolResult.fail(r.message) else ToolResult.ok(r.text.ifBlank { "(empty transcription)" })
            }
            "ocr" -> {
                val path = args.optString("path", "").trim()
                if (path.isBlank()) return ToolResult.fail("Missing 'path' (local document/image file)")
                val purpose = args.optString("purpose", "text_recognition")
                val r = CloudMediaClient.ocr(cfg, File(path), purpose)
                if (!r.ok) ToolResult.fail(r.message)
                else ToolResult.ok("Recognized ${r.pages} page(s):\n${r.text}")
            }
            "tts" -> {
                val text = args.optString("text", "")
                if (text.isBlank()) return ToolResult.fail("Missing 'text'")
                val voice = args.optString("voice", cfg.voice)
                val r = CloudMediaClient.tts(cfg, text, voice, "wav")
                if (!r.ok) return ToolResult.fail(r.message)
                try {
                    ttsOutDir.mkdirs()
                    val f = File(ttsOutDir, "tts_${System.currentTimeMillis()}.wav")
                    f.writeBytes(WavHeader.fixStreaming(r.audio))
                    ToolResult.ok("Speech synthesized: ${f.absolutePath} (${r.audio.size} bytes, voice=$voice, provider=${cfg.ttsProvider})")
                } catch (e: Throwable) {
                    ToolResult.fail("Failed to save audio: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            else -> ToolResult.fail("Unknown op. Use config / config_set / asr / ocr / tts")
        }
    }
}
