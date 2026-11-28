package net.xinkong.furagent.ui.pages
import net.xinkong.furagent.ui.OutlinedButton
import net.xinkong.furagent.ui.SegmentedChoiceRow

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.media.CloudMediaConfig
import net.xinkong.furagent.shared.media.CloudMediaConfigStore
import net.xinkong.furagent.shared.media.MediaCapabilityConfig
import net.xinkong.furagent.ui.GradientSlider
import net.xinkong.furagent.ui.PocoSwitchRow

/**
 * 云端能力配置：TTS / ASR / OCR 三项各自独立，custom 共用同一套模板字段。
 * 旧配置只有 TTS 的 ttsXxx 字段，通过 ttsCapability()/withTtsCapability() 双向映射。
 */
@Composable
fun CloudMediaForm(context: Context, modifier: Modifier = Modifier) {
    var cfg by remember { mutableStateOf(CloudMediaConfigStore.load(context.filesDir)) }

    fun update(next: CloudMediaConfig) {
        val clean = next.sanitized()
        cfg = clean
        try { CloudMediaConfigStore.save(context.filesDir, clean) } catch (_: Throwable) { }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            Localization.t("ui.cloud_media_desc"),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        PocoSwitchRow(
            title = Localization.t("ui.cloud_media_enable"),
            subtitle = null,
            checked = cfg.enabled,
            onChange = { update(cfg.copy(enabled = it)) }
        )

        Text(
            Localization.t("ui.cloud_media_shared"),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.primary
        )
        OutlinedTextField(
            value = cfg.baseUrl,
            onValueChange = { update(cfg.copy(baseUrl = it)) },
            label = { Text(Localization.t("ui.cloud_media_base_url")) },
            placeholder = { Text(CloudMediaConfig.DEFAULT_BASE_URL) },
            singleLine = true,
            enabled = cfg.enabled,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = cfg.apiKey,
            onValueChange = { update(cfg.copy(apiKey = it)) },
            label = { Text(Localization.t("ui.cloud_media_key")) },
            placeholder = { Text(Localization.t("ui.cloud_media_key_hint")) },
            singleLine = true,
            enabled = cfg.enabled,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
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
            Text(
                Localization.t("ui.cloud_media_voice"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SegmentedChoiceRow(
                options = listOf(
                    CloudMediaConfig.VOICE_STELLA to Localization.t("ui.cloud_media_voice_stella"),
                    CloudMediaConfig.VOICE_TIDE to Localization.t("ui.cloud_media_voice_tide")
                ),
                selected = cfg.voice,
                enabled = cfg.enabled,
                onPick = { update(cfg.copy(voice = it)) }
            )
        } else {
            OutlinedTextField(
                value = cfg.voice,
                onValueChange = { update(cfg.copy(voice = it)) },
                label = { Text(Localization.t("ui.cloud_media_voice")) },
                placeholder = { Text(if (cfg.ttsProvider == CloudMediaConfig.PROVIDER_OPENAI) "alloy" else "{{voice}}") },
                singleLine = true,
                enabled = cfg.enabled,
                modifier = Modifier.fillMaxWidth()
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

        // 音量滑块独占一行：旧实现在窄弹窗里与上一行的开关挤在一起，
        // 滑块被压到只剩一小截、开关也被压扁。这里显式分行并给足高度。
        Column(Modifier.fillMaxWidth()) {
            Text(
                "${Localization.t("ui.cloud_media_volume")}  ${(cfg.ttsVolume * 100).toInt()}%",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            GradientSlider(
                value = cfg.ttsVolume,
                onValueChange = { update(cfg.copy(ttsVolume = it)) },
                valueRange = 0f..1f,
                enabled = cfg.enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 32.dp)
            )
            Text(
                Localization.t("ui.cloud_media_volume_hint"),
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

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
            Text(
                title,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            if (showCapSwitch) {
                Switch(
                    checked = cap.enabled,
                    onCheckedChange = { onChanged(cap.copy(enabled = it)) },
                    enabled = globallyEnabled
                )
            }
        }
        // 三档等宽：统一走 SegmentedChoiceRow，窄屏上 "Custom" 不再被挤成竖排。
        SegmentedChoiceRow(
            options = providers.map { p ->
                p to when (p) {
                    CloudMediaConfig.PROVIDER_DEEPSEEK -> "DeepSeek"
                    CloudMediaConfig.PROVIDER_OPENAI -> "OpenAI"
                    else -> "Custom"
                }
            },
            selected = cap.provider,
            enabled = globallyEnabled,
            onPick = { onChanged(cap.copy(provider = it)) }
        )

        when (cap.provider) {
            CloudMediaConfig.PROVIDER_CUSTOM -> {
                OutlinedTextField(
                    value = cap.url,
                    onValueChange = { onChanged(cap.copy(url = it)) },
                    label = { Text(Localization.t("ui.cloud_media_url")) },
                    placeholder = { Text("http://localhost:9872/run/predict") },
                    singleLine = true,
                    enabled = active,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = cap.method,
                        onValueChange = { onChanged(cap.copy(method = it)) },
                        label = { Text(Localization.t("ui.cloud_media_method")) },
                        placeholder = { Text("POST") },
                        singleLine = true,
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = cap.encoding,
                        onValueChange = { onChanged(cap.copy(encoding = it)) },
                        label = { Text(Localization.t("ui.cloud_media_encoding")) },
                        placeholder = { Text("base64") },
                        singleLine = true,
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = cap.headers,
                    onValueChange = { onChanged(cap.copy(headers = it)) },
                    label = { Text(Localization.t("ui.cloud_media_headers")) },
                    placeholder = { Text("{\"Content-Type\":\"application/json\"}") },
                    enabled = active,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = cap.body,
                    onValueChange = { onChanged(cap.copy(body = it)) },
                    label = { Text(Localization.t("ui.cloud_media_body")) },
                    placeholder = { Text("{\"text\":\"{{text}}\"}") },
                    enabled = active,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = cap.resultField,
                        onValueChange = { onChanged(cap.copy(resultField = it)) },
                        label = { Text(Localization.t("ui.cloud_media_result_field")) },
                        placeholder = { Text("data.0") },
                        singleLine = true,
                        enabled = active,
                        modifier = Modifier.weight(1f)
                    )
                    if (showFileField) {
                        OutlinedTextField(
                            value = cap.fileField,
                            onValueChange = { onChanged(cap.copy(fileField = it)) },
                            label = { Text(Localization.t("ui.cloud_media_file_field")) },
                            placeholder = { Text("file") },
                            singleLine = true,
                            enabled = active,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text(
                    Localization.t("ui.cloud_media_custom_hint"),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            else -> Text(
                Localization.t("ui.cloud_media_preset_hint", title),
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 聊天页右上角图标按钮的弹窗内容（由 MainActivity 控制显隐）。 */
@Composable
fun CloudMediaDialogContent(context: Context) {
    CloudMediaForm(context, modifier = Modifier.fillMaxWidth())
}
