package net.xinkong.furagent.tools

import net.xinkong.furagent.data.appPrefs

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.data.SettingsStore
import net.xinkong.furagent.shared.util.SettingsContract
import net.xinkong.furagent.shared.util.ProtocolText
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机端 AI 自改设置：读写 SharedPreferences(FurAgentPrefs)，与桌面 settings 工具同构。
 *
 * 手机没有 settings.json，设置是 prefs 的扁平键。这里维护一张「AI 友好键 → prefs 键」映射：
 * 双端对 AI 暴露一致的驼峰键（如 currentProfileId），底层各自落到原生存储。
 */
object SettingsTools {

    /** AI 键 → prefs 键。只列白名单，避免拼错键名写垃圾字段。 */
    private val KEY_MAP: Map<String, String> = mapOf(
        "currentProfileId" to "current_profile_id",
        "imageProfileId" to "image_profile_id",
        "summaryProfileId" to "summary_profile_id",
        "compactProfileId" to "compact_profile_id",
        "subAgentProfileId" to "sub_agent_profile_id",
        "maxToolCallLoops" to "max_tool_call_loops",
        "contextTokenBudgetK" to "context_token_budget_k",
        "expertPreset" to "expert_preset",
        "languageMode" to "language_mode",
        "autoSpeak" to "auto_speak_replies",
        "notifyFinalReply" to "notify_final_reply",
        "enableMemory" to "enable_memory",
        "enableNewSessionSuggest" to "enable_new_session_suggest",
        "fileBackupEnabled" to "file_backup_enabled",
        "showTokenBar" to "show_token_bar",
        "showModifiedFiles" to "show_modified_files",
        "requireConfirmDelete" to "confirm_delete",
        "requireConfirmWrite" to "confirm_write",
        "requireConfirmShell" to "confirm_shell",
        "requireConfirmPython" to "confirm_python",
        "requireConfirmUiAction" to "confirm_ui_action",
        "requireConfirmRemoteCall" to "confirm_remote_call",
        "disabledTools" to "disabled_tools",
        "hiddenSettings" to "hidden_settings",
        "notifyTools" to "notify_tools",
        "notificationMode" to "notification_mode",
        "customSystemPrompt" to "custom_system",
        "pcBridgeEnabled" to "pc_bridge_enabled",
        "pcBridgeHost" to "pc_bridge_host",
        "pcBridgePort" to "pc_bridge_port",
        "pcReceiveDir" to "pc_receive_dir",
        "imageCompress" to "image_compress",
        "imageCompressQuality" to "image_compress_quality",
        "imageCompressMaxDim" to "image_compress_max_dim",
        "thinkingLevel" to "thinking_level",
        "profiles" to "model_profiles",
    )

    /** 布尔键：写值时必须转 Boolean，避免字符串 "false" 被当成 true。 */
    private val BOOL_KEYS = setOf(
        "autoSpeak", "enableMemory", "enableNewSessionSuggest", "fileBackupEnabled",
        "showTokenBar", "showModifiedFiles",
        "requireConfirmDelete", "requireConfirmWrite", "requireConfirmShell",
        "requireConfirmPython", "requireConfirmUiAction", "requireConfirmRemoteCall",
        "pcBridgeEnabled", "imageCompress",
    )
    private val INT_KEYS = setOf(
        "maxToolCallLoops", "contextTokenBudgetK", "pcBridgePort",
        "imageCompressQuality", "imageCompressMaxDim",
    )
    private val SET_KEYS = setOf("disabledTools", "hiddenSettings", "notifyTools")

    private fun prefs(context: Context) =
        context.appPrefs()

    fun keys(): Set<String> = KEY_MAP.keys

    /** 读取一个键的当前值（凭据已脱敏）。 */
    private fun readValue(context: Context, key: String, p: android.content.SharedPreferences): Any? {
        val prefKey = KEY_MAP[key] ?: return null
        return when (key) {
            "profiles" -> {
                val raw = p.getString(prefKey, "") ?: ""
                if (raw.isBlank()) return JSONArray()
                try {
                    JSONArray(raw).apply {
                        for (i in 0 until length()) {
                            optJSONObject(i)?.let { o ->
                                if (o.has("apiKey")) o.put("apiKey", SettingsContract.mask("apiKey", o.optString("apiKey")))
                            }
                        }
                    }
                } catch (_: Exception) { JSONArray() }
            }
            in BOOL_KEYS -> p.getBoolean(prefKey, false)
            in INT_KEYS -> p.getInt(prefKey, 0)
            in SET_KEYS -> (p.getString(prefKey, "") ?: "").split("|").filter { it.isNotBlank() }
            else -> p.getString(prefKey, "") ?: ""
        }
    }

    fun execute(args: JSONObject, context: Context, current: AppSettings): String {
        return when (args.optString("op", SettingsContract.OP_LIST).lowercase()) {
            SettingsContract.OP_LIST ->
                "${ProtocolText.EDITABLE_KEYS_PHONE}\n" + KEY_MAP.keys.sorted().joinToString("\n") { "- $it" } +
                        "\n\n${ProtocolText.KEYS_MASKED_HINT}"
            SettingsContract.OP_GET -> {
                val p = prefs(context)
                val keys = SettingsContract.readKeys(args)
                if (keys.isEmpty()) {
                    val out = JSONObject()
                    KEY_MAP.keys.sorted().forEach { out.put(it, readValue(context, it, p)) }
                    return out.toString(2)
                }
                buildString {
                    keys.forEach { key ->
                        append(key).append(" = ")
                        if (key !in KEY_MAP) append(ProtocolText.UNKNOWN_KEY_HINT)
                        else append(SettingsContract.mask(key, readValue(context, key, p)))
                        append('\n')
                    }
                }.trim()
            }
            SettingsContract.OP_SET -> {
                val key = args.optString("key", "").trim()
                if (key.isBlank()) return "${ProtocolText.FAILED}${ProtocolText.KEY_REQUIRED}"
                val prefKey = KEY_MAP[key] ?: return "${ProtocolText.FAILED}${ProtocolText.UNKNOWN_KEY} $key (${ProtocolText.SEE_VALID_KEYS})"
                if (!args.has("value")) return "${ProtocolText.FAILED}${ProtocolText.VALUE_REQUIRED}"
                val p = prefs(context)
                val before = SettingsContract.mask(key, readValue(context, key, p))
                val v = args.get("value") ?: return "${ProtocolText.FAILED}${ProtocolText.VALUE_REQUIRED}"
                try {
                    p.edit().apply {
                        when (key) {
                            "profiles" -> {
                                // 手机端 profiles 存明文 apiKey（prefs 私有目录），保持原格式。
                                // 但 AI 可能把 get 返回的脱敏占位符原样写回，必须还原旧 key。
                                val incoming = v as? JSONArray ?: JSONArray(v.toString())
                                val oldRaw = p.getString(prefKey, "") ?: ""
                                val oldArr = try { if (oldRaw.isBlank()) JSONArray() else JSONArray(oldRaw) }
                                             catch (_: Exception) { JSONArray() }
                                for (i in 0 until incoming.length()) {
                                    val item = incoming.optJSONObject(i) ?: continue
                                    val rawKey = item.optString("apiKey", "")
                                    if (SettingsContract.isMasked(rawKey)) {
                                        val oldKey = oldArr.optJSONObject(i)?.optString("apiKey", "") ?: ""
                                        if (oldKey.isNotBlank()) item.put("apiKey", oldKey) else item.remove("apiKey")
                                    }
                                }
                                putString(prefKey, incoming.toString())
                            }
                            in BOOL_KEYS -> putBoolean(prefKey, when (v) {
                                is Boolean -> v
                                is String -> v.equals("true", ignoreCase = true)
                                else -> false
                            })
                            in INT_KEYS -> putInt(prefKey, when (v) {
                                is Number -> v.toInt()
                                is String -> v.toIntOrNull() ?: 0
                                else -> 0
                            })
                            in SET_KEYS -> {
                                val joined = when (v) {
                                    is JSONArray -> (0 until v.length()).joinToString("|") { v.optString(it) }
                                    is String -> v
                                    else -> v.toString()
                                }
                                putString(prefKey, joined)
                            }
                            else -> putString(prefKey, v.toString())
                        }
                    }.apply()
                    // 用 SettingsStore 统一重载，任何字段类型异常都会在这里暴露。
                    val reloaded = SettingsStore.load(p)
                    net.xinkong.furagent.bridge.PcBridgeClient.updateSettings(reloaded)
                    net.xinkong.furagent.core.SettingsRefreshBus.post()
                    "${ProtocolText.SET} $key: $before → ${SettingsContract.redactValue(key, v)} (${ProtocolText.REOPEN_HINT})"
                } catch (e: Exception) {
                    "${ProtocolText.FAILED}${ProtocolText.FAILED_TO_WRITE} $key: ${e.describe}"
                }
            }
            else -> "${ProtocolText.FAILED}${ProtocolText.OP_MUST_BE} get / set / list"
        }
    }
}
