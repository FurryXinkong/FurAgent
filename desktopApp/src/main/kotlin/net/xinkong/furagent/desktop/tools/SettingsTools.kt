package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import net.xinkong.furagent.shared.util.describe

import net.xinkong.furagent.desktop.core.UiRefreshBus
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.data.DesktopSettings
import net.xinkong.furagent.desktop.data.DesktopSettingsHolder
import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.SettingsContract
import net.xinkong.furagent.shared.util.ProtocolText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 桌面端 AI 自改设置：等价于 FurAgent MCP 的 get_settings / set_setting。
 *
 * 与 MCP 的差别：MCP 面向外部调用方（token + 127.0.0.1 鉴权）；
 * 本工具是内置能力，凭据脱敏回灌，写盘后同步内存副本并通知 UI 刷新。
 */
object SettingsTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    /** 桌面 settings.json 允许 AI 读写的顶层键（共享键 + 平台独有键）。 */
    private val DESKTOP_KEYS: Set<String> = (SettingsContract.COMMON_KEYS + listOf(
        "profiles", "apiKeySource", "port", "receiveDir", "themeMode",
        "closeToTray", "launchOnBoot", "floatingWindowEnabled",
        "tempCleanupDays", "systemPromptMode", "systemPromptFull", "customToolPaths",
        "collapsedGroups", "requireConfirmSkill",
    )).toSet()

    val TOOLS = listOf(
        ToolDef(
            name = SettingsContract.TOOL_NAME,
            displayName = "设置",
            description = SettingsContract.DESCRIPTION,
            paramsSchema = SettingsContract.parametersSchema().toString()
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    private fun settingsFile(): File = File(DesktopPaths.configDir(), "settings.json")

    private fun readJson(): JSONObject? = try {
        val f = settingsFile()
        if (!f.isFile) null else JSONObject(f.readText(Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }

    fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != SettingsContract.TOOL_NAME) return null
        return when (args.optString("op", SettingsContract.OP_LIST).lowercase()) {
            SettingsContract.OP_LIST -> ToolResult.ok(
                "${ProtocolText.EDITABLE_KEYS_DESKTOP}\n" + DESKTOP_KEYS.sorted().joinToString("\n") { "- $it" } +
                        "\n\n${ProtocolText.KEYS_MASKED_HINT}"
            )
            SettingsContract.OP_GET -> doGet(args)
            SettingsContract.OP_SET -> doSet(args)
            else -> ToolResult.fail("${ProtocolText.OP_MUST_BE} get / set / list")
        }
    }

    private fun doGet(args: JSONObject): ToolResult {
        val json = readJson() ?: return ToolResult.fail(ProtocolText.READ_SETTINGS_FAILED)
        val keys = SettingsContract.readKeys(args)
        if (keys.isEmpty()) return ToolResult.ok(SettingsContract.redact(json).toString(2))
        val sb = StringBuilder()
        keys.forEach { key ->
            sb.append("$key = ").append(
                when {
                    key !in DESKTOP_KEYS -> ProtocolText.UNKNOWN_KEY_HINT
                    !json.has(key) -> ProtocolText.UNSET
                    // profiles 含嵌套 apiKey，必须走递归脱敏，不能只 mask 顶层键。
                    else -> SettingsContract.redactValue(key, json.get(key))
                }
            ).append('\n')
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private fun doSet(args: JSONObject): ToolResult {
        val key = args.str("key")
        if (key.isBlank()) return ToolResult.fail(ProtocolText.KEY_REQUIRED)
        if (key !in DESKTOP_KEYS) return ToolResult.fail("${ProtocolText.UNKNOWN_KEY} $key (${ProtocolText.SEE_VALID_KEYS})")
        if (!args.has("value")) return ToolResult.fail(ProtocolText.VALUE_REQUIRED)

        val json = readJson() ?: return ToolResult.fail(ProtocolText.READ_SETTINGS_FAILED)
        val old = if (json.has(key)) SettingsContract.redactValue(key, json.get(key)) else ProtocolText.UNSET
        val value = args.get("value") ?: return ToolResult.fail(ProtocolText.VALUE_REQUIRED)

        // profiles 里的 apiKey 必须保持混淆存储。SecretCodec.obfuscate 幂等，
        // 对明文和已混淆串都只包一层，直接调用即可，不能自己判断前缀。
        if (key == "profiles" && value is JSONArray) {
            val oldProfiles = if (json.has("profiles")) json.optJSONArray("profiles") else null
            for (i in 0 until value.length()) {
                val p = value.optJSONObject(i) ?: continue
                val raw = p.optString("apiKey", "")
                when {
                    SettingsContract.isMasked(raw) -> {
                        // AI 拿着 get 的脱敏结果原样写回：用旧值还原，绝不能把占位符存成 key。
                        val oldKey = oldProfiles?.optJSONObject(i)?.optString("apiKey", "") ?: ""
                        if (oldKey.isNotBlank()) p.put("apiKey", oldKey) else p.remove("apiKey")
                    }
                    raw.isNotBlank() -> p.put("apiKey", SecretCodec.obfuscate(raw))
                }
            }
        }
        json.put(key, value)
        return try {
            val dir = DesktopPaths.configDir()
            if (!dir.exists()) dir.mkdirs()
            settingsFile().writeText(json.toString(2), Charsets.UTF_8)
            // 同步内存副本，否则本轮之后的轮次仍用旧设置。
            DesktopSettingsHolder.current = DesktopSettings.load()
            UiRefreshBus.post(UiRefreshBus.RefreshEvent.Settings)
            ToolResult.ok("${ProtocolText.SET} $key: $old → ${SettingsContract.redactValue(key, value)} (${ProtocolText.REOPEN_HINT})")
        } catch (e: Exception) {
            ToolResult.fail("${ProtocolText.WRITE_FAILED}${e.describe}")
        }
    }
}
