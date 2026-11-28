package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.media.CloudMediaConfig
import net.xinkong.furagent.shared.media.CloudMediaConfigStore
import net.xinkong.furagent.shared.media.MediaCapabilityConfig
import net.xinkong.furagent.shared.ui.Radius

/**
 * 云端能力配置：TTS / ASR / OCR 三项各自独立。
 *
 * 每项都有独立的开关与适配方式；custom 用同一套 url/method/headers/body/resultField
 * 字段描述请求，由 Java/OkHttp 执行。旧配置里只有 TTS 的 ttsXxx 字段，
 * 通过 [CloudMediaConfig.ttsCapability] / [CloudMediaConfig.withTtsCapability] 双向映射，
 * 升级后无需重新填写。
 */
@Composable
fun CloudMediaForm(modifier: Modifier = Modifier) {
    val root = DesktopPaths.dataDir()
    var cfg by remember(root) { mutableStateOf(CloudMediaConfigStore.load(root)) }

    fun update(next: CloudMediaConfig) {
        val clean = next.sanitized()
        cfg = clean
        try {
            CloudMediaConfigStore.save(root, clean)
        } catch (e: Throwable) {
            ToastBus.error("Failed to save cloud media settings: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(Localization.t("ui.cloud_media_desc"), fontSize = 11.sp, color = TextSecondary())

        GlassSwitchRow(
            title = Localization.t("ui.cloud_media_enable"),
            checked = cfg.enabled,
            onChange = { update(cfg.copy(enabled = it)) }
        )

        // 共享凭据：预设 provider 用；custom provider 可在各自区块里覆盖。
        Text(Localization.t("ui.cloud_media_shared"), fontSize = 12.sp, color = AccentColor())
        GlassTextField(
            value = cfg.baseUrl,
            onValueChange = { update(cfg.copy(baseUrl = it)) },
            label = Localization.t("ui.cloud_media_base_url"),
            placeholder = CloudMediaConfig.DEFAULT_BASE_URL,
            enabled = cfg.enabled
        )
        GlassTextField(
            value = cfg.apiKey,
            onValueChange = { update(cfg.copy(apiKey = it)) },
            label = Localization.t("ui.cloud_media_key"),
            placeholder = Localization.t("ui.cloud_media_key_hint"),
            enabled = cfg.enabled,
            visualTransformation = PasswordVisualTransformation()
        )

        CapabilityBlock(
            title = "TTS",
            cap = cfg.ttsCapability(),
            providers = CloudMediaConfig.TTS_PROVIDERS,
            globallyEnabled = cfg.enabled,
            showCapSwitch = false,
            showFileField = false,
            onChanged = { update(cfg.withTtsCapability(it)) }
        )
        // 海星/暗潮是 DeepSeek 专用音色；OpenAI 与 custom 用各自的 voice 名。
        if (cfg.ttsProvider == CloudMediaConfig.PROVIDER_DEEPSEEK) {
            Text(Localization.t("ui.cloud_media_voice"), fontSize = 12.sp, color = TextSecondary())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassChip(
                    text = Localization.t("ui.cloud_media_voice_stella"),
                    selected = cfg.voice == CloudMediaConfig.VOICE_STELLA
                ) { update(cfg.copy(voice = CloudMediaConfig.VOICE_STELLA)) }
                GlassChip(
                    text = Localization.t("ui.cloud_media_voice_tide"),
                    selected = cfg.voice == CloudMediaConfig.VOICE_TIDE
                ) { update(cfg.copy(voice = CloudMediaConfig.VOICE_TIDE)) }
            }
        } else {
            GlassTextField(
                value = cfg.voice,
                onValueChange = { update(cfg.copy(voice = it)) },
                label = Localization.t("ui.cloud_media_voice"),
                placeholder = if (cfg.ttsProvider == CloudMediaConfig.PROVIDER_OPENAI) "alloy" else "{{voice}}",
                enabled = cfg.enabled
            )
        }

        CapabilityBlock(
            title = "ASR",
            cap = cfg.asr,
            providers = listOf(CloudMediaConfig.PROVIDER_DEEPSEEK, CloudMediaConfig.PROVIDER_CUSTOM),
            globallyEnabled = cfg.enabled,
            showCapSwitch = true,
            showFileField = true,
            onChanged = { update(cfg.copy(asr = it)) }
        )
        CapabilityBlock(
            title = "OCR",
            cap = cfg.ocr,
            providers = listOf(CloudMediaConfig.PROVIDER_DEEPSEEK, CloudMediaConfig.PROVIDER_CUSTOM),
            globallyEnabled = cfg.enabled,
            showCapSwitch = true,
            showFileField = true,
            onChanged = { update(cfg.copy(ocr = it)) }
        )

        // 音量滑块只影响本地播放，不进合成缓存指纹。
        Text(
            "${Localization.t("ui.cloud_media_volume")}  ${(cfg.ttsVolume * 100).toInt()}%",
            fontSize = 12.sp,
            color = TextSecondary()
        )
        GradientSlider(
            value = cfg.ttsVolume,
            onValueChange = { update(cfg.copy(ttsVolume = it)) },
            valueRange = 0f..1f,
            enabled = cfg.enabled,
            modifier = Modifier.fillMaxWidth()
        )
        Text(Localization.t("ui.cloud_media_volume_hint"), fontSize = 10.sp, color = TextMuted())
    }
}

/**
 * 单个能力的配置区块。custom 字段对 TTS / ASR / OCR 完全一致，
 * 差别只在 ASR/OCR 多一个 multipart 上传字段名。
 */
@Composable
private fun CapabilityBlock(
    title: String,
    cap: MediaCapabilityConfig,
    providers: List<String>,
    globallyEnabled: Boolean,
    showCapSwitch: Boolean,
    showFileField: Boolean,
    onChanged: (MediaCapabilityConfig) -> Unit
) {
    val active = globallyEnabled && cap.enabled
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 13.sp, color = AccentColor(), modifier = Modifier.weight(1f))
            if (showCapSwitch) {
                Switch(
                    checked = cap.enabled,
                    onCheckedChange = { onChanged(cap.copy(enabled = it)) },
                    enabled = globallyEnabled,
                    colors = glassSwitchColors()
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            providers.forEach { p ->
                GlassChip(
                    text = when (p) {
                        CloudMediaConfig.PROVIDER_DEEPSEEK -> "DeepSeek"
                        CloudMediaConfig.PROVIDER_OPENAI -> "OpenAI"
                        else -> "Custom"
                    },
                    selected = cap.provider == p
                ) { if (globallyEnabled) onChanged(cap.copy(provider = p)) }
            }
        }

        when (cap.provider) {
            CloudMediaConfig.PROVIDER_CUSTOM -> {
                GlassTextField(
                    value = cap.url,
                    onValueChange = { onChanged(cap.copy(url = it)) },
                    label = Localization.t("ui.cloud_media_url"),
                    placeholder = "http://localhost:9872/run/predict",
                    enabled = active
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassTextField(
                        value = cap.method,
                        onValueChange = { onChanged(cap.copy(method = it)) },
                        label = Localization.t("ui.cloud_media_method"),
                        placeholder = "POST",
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                    GlassTextField(
                        value = cap.encoding,
                        onValueChange = { onChanged(cap.copy(encoding = it)) },
                        label = Localization.t("ui.cloud_media_encoding"),
                        placeholder = "base64",
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                }
                GlassTextField(
                    value = cap.headers,
                    onValueChange = { onChanged(cap.copy(headers = it)) },
                    label = Localization.t("ui.cloud_media_headers"),
                    placeholder = "{\"Content-Type\":\"application/json\"}",
                    enabled = active,
                    singleLine = false,
                    minLines = 2
                )
                GlassTextField(
                    value = cap.body,
                    onValueChange = { onChanged(cap.copy(body = it)) },
                    label = Localization.t("ui.cloud_media_body"),
                    placeholder = "{\"text\":\"{{text}}\"}",
                    enabled = active,
                    singleLine = false,
                    minLines = 3,
                    monospace = true
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassTextField(
                        value = cap.resultField,
                        onValueChange = { onChanged(cap.copy(resultField = it)) },
                        label = Localization.t("ui.cloud_media_result_field"),
                        placeholder = "data.0",
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                    if (showFileField) {
                        GlassTextField(
                            value = cap.fileField,
                            onValueChange = { onChanged(cap.copy(fileField = it)) },
                            label = Localization.t("ui.cloud_media_file_field"),
                            placeholder = "file",
                            enabled = active,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text(Localization.t("ui.cloud_media_custom_hint"), fontSize = 10.sp, color = TextMuted())
            }
            else -> Text(
                Localization.t("ui.cloud_media_preset_hint", title),
                fontSize = 10.sp,
                color = TextMuted()
            )
        }
    }
}

/** 聊天输入区顶栏的「云端能力」按钮 + 弹窗（唯一配置入口）。 */
@Composable
fun CloudMediaButton() {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(
        onClick = { open = true },
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        border = BorderStroke(1.dp, BorderSubtle()),
        shape = RoundedCornerShape(Radius.TINY),
        modifier = Modifier.height(26.dp)
    ) {
        Text(Localization.t("ui.cloud_media_short"), fontSize = 12.sp, color = TextSecondary())
    }
    if (open) {
        GlassDialog(
            title = Localization.t("ui.cloud_media"),
            onDismiss = { open = false },
            fullScreen = true,
            width = 560.dp,
            content = { CloudMediaForm() },
            actions = {
                TextButton(onClick = { EditorPageBus.close() }) {
                    Text(Localization.t("common.done"), color = AccentColor())
                }
            }
        )
    }
}
