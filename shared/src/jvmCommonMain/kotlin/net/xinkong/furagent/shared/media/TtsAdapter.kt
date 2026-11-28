package net.xinkong.furagent.shared.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 通用 TTS 适配层——FurAgent 是通用 agent，不绑死任何一家服务。
 *
 * 三套 provider 全在 Java/Kotlin 侧执行，无 Python 依赖、双端一致：
 *  - deepseek：POST {baseUrl}/tools/tts
 *  - openai：POST {baseUrl}/audio/speech
 *  - custom：JSON 模板驱动（URL/headers/body/响应字段），AI 填一段 JSON 即可适配
 *    任意 HTTP TTS（GPT-SoVITS Gradio /run/predict、火山、自建网关……）
 *
 * 输出统一为修复过头部的标准 WAV 到 [outWav]，供播放器/缓存直接使用。
 */
object TtsAdapter {

    suspend fun synthesize(
        cfg: CloudMediaConfig,
        text: String,
        outWav: File,
        voice: String = cfg.voice
    ): CloudMediaResult = withContext(Dispatchers.IO) {
        val result = CloudMediaClient.tts(cfg, text, voice)
        if (!result.ok || result.audio.isEmpty()) return@withContext result
        try {
            outWav.parentFile?.mkdirs()
            outWav.writeBytes(WavHeader.fixStreaming(result.audio))
            CloudMediaResult(true, message = cfg.ttsProvider)
        } catch (t: Throwable) {
            CloudMediaResult(false, t.message ?: "Failed to write TTS output")
        }
    }
}
