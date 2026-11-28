package net.xinkong.furagent.shared.util

import org.json.JSONObject

/**
 * 双端「AI 自改设置」工具的共享契约（对齐 FurAgent MCP 的 furagent_get_settings / set_setting）。
 *
 * 职责边界：只定义工具名、参数/schema、字段目录与脱敏规则；
 * 真正的读写由各端实现——手机是 SharedPreferences，桌面是 settings.json，
 * 存储结构不同，强行合并反而会把两端搞坏。
 *
 * 安全语义：
 * - 读：apiKey / apiKeySource 等凭据一律脱敏，绝不回灌进对话上下文；
 * - 写：允许写凭据（否则 AI 无法帮用户配模型），但返回里只回显脱敏后的值；
 * - 键：只认白名单顶层字段，拒绝未知键，防止 AI 拼错键名写入垃圾字段。
 */
object SettingsContract {
    const val TOOL_NAME = "settings"

    const val OP_GET = "get"
    const val OP_SET = "set"
    const val OP_LIST = "list"

    /** 凭据类字段：读取与回显一律脱敏。 */
    private val SECRET_KEYS = setOf("apiKey", "apiKeySource")

    /** 两端共享的通用设置键。平台独有键（如手机 pc_*、桌面 port）由各端自行补充。 */
    val COMMON_KEYS: List<String> = listOf(
        "currentProfileId", "imageProfileId", "summaryProfileId",
        "compactProfileId", "subAgentProfileId",
        "maxToolCallLoops", "maxTurns", "contextTokenBudgetK",
        "thinkingLevel", "expertPreset", "languageMode",
        "autoSpeak", "autoSpeakReplies", "notifyFinalReply",
        "requireConfirmWrite", "requireConfirmDelete", "requireConfirmShell",
        "requireConfirmPython", "requireConfirmUiAction", "requireConfirmRemoteCall",
        "requireConfirmSkill",
        "disabledTools", "hiddenSettings",
        "enableMemory", "enableNewSessionSuggest", "fileBackupEnabled",
        "showTokenBar", "showModifiedFiles", "systemPromptAddon",
    )

    val DESCRIPTION: String =
        "Read and update this device's own settings (phone or computer), equivalent to FurAgent MCP's get_settings/set_setting. " +
        "op=list lists editable keys; op=get reads one or more keys (key for one key or comma-separated keys, keys for a string array; omit both for all; credential fields are masked); " +
        "op=set changes one key and saves it immediately (key + value, value is a JSON value). " +
        "Changes persist at once: model settings apply next turn, and some UI settings need the page reopened. " +
        "requireConfirm* settings are deliberate safety gates, so keep them on unless the user explicitly asks to change them."

    fun parametersSchema(): JSONObject = JSONObject(
        """{"type":"object","properties":{"op":{"type":"string","enum":["get","set","list"],"description":"Defaults to list"},"key":{"type":"string","description":"For get: one key or comma-separated keys. For set: exactly one key."},"keys":{"type":"array","items":{"type":"string"},"description":"For get: read multiple keys at once (preferred over comma-separated key)"},"value":{"description":"New JSON value for set (string/number/boolean/array/object)"}},"required":[]}"""
    )

    /**
     * op=get 的键解析：兼容 key=单键、key=逗号分隔、key=[数组]、keys=[数组] 四种传法。
     * 顺序稳定、去重，空值忽略；全部为空表示调用方要读全部设置。
     */
    fun readKeys(args: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        fun collect(v: Any?) {
            when (v) {
                is org.json.JSONArray -> for (i in 0 until v.length()) collect(v.opt(i))
                is String -> v.split(',').map { it.trim() }.filter { it.isNotBlank() }.forEach(out::add)
                else -> if (v != null) collect(v.toString())
            }
        }
        collect(args.opt("keys"))
        collect(args.opt("key"))
        return out.toList()
    }

    /** 按顶层键脱敏单个值：profiles 这类嵌套对象里的 apiKey 也必须藏住。 */
    fun redactValue(key: String, value: Any?): Any? =
        redact(JSONObject().put(key, value)).opt(key)

    /** 脱敏：凭据字段不返回真实值，只说明是否已配置。 */
    fun mask(key: String, value: Any?): Any? = when {
        key in SECRET_KEYS -> if (value == null || value.toString().isBlank()) MASKED_UNSET else MASKED_SET
        else -> value
    }

    /** 读取时用于替代凭据的占位符；写回时必须还原成旧值，不能当真值存盘。 */
    const val MASKED_SET = ProtocolText.SET_HIDDEN
    const val MASKED_UNSET = ProtocolText.UNSET

    fun isMasked(v: Any?): Boolean = when (v) {
        MASKED_SET, MASKED_UNSET -> true
        else -> false
    }

    fun isSecret(key: String): Boolean = key in SECRET_KEYS

    /**
     * 递归脱敏整个设置对象：profiles 数组里的 apiKey 也必须隐藏。
     * 桌面 settings.json 存的是混淆值（非明文），但仍不回灌进上下文。
     */
    fun redact(obj: JSONObject): JSONObject {
        val out = JSONObject()
        obj.keys().forEach { key ->
            val v = obj[key]
            out.put(key, when (v) {
                is JSONObject -> redact(v)
                is org.json.JSONArray -> org.json.JSONArray().apply {
                    for (i in 0 until v.length()) {
                        val item = v.opt(i)
                        put(if (item is JSONObject) redact(item) else item)
                    }
                }
                else -> mask(key, v)
            })
        }
        return out
    }
}
