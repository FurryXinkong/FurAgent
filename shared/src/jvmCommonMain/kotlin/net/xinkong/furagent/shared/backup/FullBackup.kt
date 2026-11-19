package net.xinkong.furagent.shared.backup

import org.json.JSONArray
import org.json.JSONObject

/**
 * 全量备份格式（v3）—— "包含任何东西"的单一契约。
 *
 * 设计要点：
 * 1. 与旧的 version=2 备份（只有 sessions + 部分手写 settings + memory）完全分开：
 *    旧包靠 `root.has("sessions")/("settings")` 识别，新包靠 [FORMAT] + [VERSION]。
 * 2. settings 不再逐字段手抄：由各端把"本端设置的完整真相源"整体塞进一个 JSONObject
 *    （桌面直接读 settings.json 原文；手机整体 dump 全部 SharedPreferences）。
 * 3. 其余所有持久化数据统一走 [files]：逻辑名（相对路径）→ 原文本。导出方递归收集
 *    数据根目录下相关文件，导入方按逻辑名原样写回 —— 新增文件只要落在根目录就自动进包，
 *    不再依赖"手写字段/路径清单"，从机制上杜绝遗漏。
 * 4. 敏感值（apiKey / token）由各端在写入 files/settings 前用 SecretCodec 混淆（沿用 v2）。
 *
 * 本文件是纯逻辑：不碰 java.io.File / android.Context，只做 JSONObject ⇄ 领域对象转换。
 */
object FullBackup {
    const val FORMAT = "furagent-full-backup"
    const val VERSION = 3

    enum class Strategy { OVERWRITE, MERGE }

    data class Parsed(
        val device: String,
        val createdAt: Long,
        val settings: JSONObject?,
        /** 逻辑名 → 原文本 */
        val files: Map<String, String>,
        val sessions: JSONArray?,
        val memory: JSONArray?,
        val summary: JSONObject?
    )

    /** 是否为新格式全量包。 */
    fun isFullBackup(root: JSONObject): Boolean =
        FORMAT == root.optString("format", "") && VERSION == root.optInt("version", -1)

    /**
     * 序列化。各端负责把已采集好的原始快照传进来。
     * @param settings 本端设置完整快照（可含混淆后的 apiKey）
     * @param files 逻辑名→文本，覆盖所有文件类持久化数据
     */
    fun serialize(
        device: String,
        settings: JSONObject?,
        files: Map<String, String>,
        sessions: JSONArray?,
        memory: JSONArray?,
        createdAt: Long = System.currentTimeMillis()
    ): String {
        val root = JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("createdAt", createdAt)
            put("device", device)
            if (settings != null) put("settings", settings)
            put("files", JSONObject().apply {
                files.toSortedMap().forEach { (k, v) -> put(k, v) }
            })
            if (sessions != null) put("sessions", sessions)
            if (memory != null) put("memory", memory)
            put("summary", JSONObject().apply {
                put("settings", if (settings != null) 1 else 0)
                put("files", files.size)
                put("sessions", sessions?.length() ?: 0)
                put("memory", memory?.length() ?: 0)
            })
        }
        return root.toString(2)
    }

    /** 解析并校验。格式/版本不合法抛 IllegalArgumentException。 */
    fun parse(text: String): Parsed {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("备份文件不是合法 JSON：${e.message}")
        }
        val format = root.optString("format", "")
        if (format != FORMAT) {
            throw IllegalArgumentException("不是全量备份格式（format=$format）")
        }
        val version = root.optInt("version", -1)
        if (version > VERSION) {
            throw IllegalArgumentException("备份版本 $version 高于当前支持的 $VERSION，请升级 FurAgent")
        }
        if (version < 1) {
            throw IllegalArgumentException("备份版本无效：$version")
        }
        val files = mutableMapOf<String, String>()
        root.optJSONObject("files")?.let { obj ->
            obj.keys().forEach { key ->
                val v = obj.optString(key, "")
                // 防目录穿越：逻辑名不允许 .. / 绝对路径 / 反斜杠
                if (isSafeLogicalName(key)) files[key] = v
            }
        }
        return Parsed(
            device = root.optString("device", ""),
            createdAt = root.optLong("createdAt", 0L),
            settings = root.optJSONObject("settings"),
            files = files,
            sessions = root.optJSONArray("sessions"),
            memory = root.optJSONArray("memory"),
            summary = root.optJSONObject("summary")
        )
    }

    /** 逻辑名安全检查：相对路径、无 .. 段、无反斜杠、非空。 */
    fun isSafeLogicalName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.startsWith("/") || name.contains("\\")) return false
        return name.split("/").none { it == ".." }
    }

    /** 给 UI 预览用的可读摘要。 */
    fun describe(parsed: Parsed): String = buildString {
        appendLine("全量备份（来自 ${parsed.device.ifBlank { "未知设备" }}）")
        parsed.summary?.let { s ->
            appendLine("设置：${s.optInt("settings", 0)} 份 · 配置/数据文件：${s.optInt("files", 0)} 个")
            appendLine("会话：${s.optInt("sessions", 0)} 条 · 记忆：${s.optInt("memory", 0)} 条")
        } ?: run {
            appendLine("配置文件：${parsed.files.size} 个")
            appendLine("会话：${parsed.sessions?.length() ?: 0} 条 · 记忆：${parsed.memory?.length() ?: 0} 条")
        }
        if (parsed.files.isNotEmpty()) {
            appendLine("文件明细（前 20）：")
            parsed.files.keys.sorted().take(20).forEach { appendLine("  - $it") }
            if (parsed.files.size > 20) appendLine("  - …还有 ${parsed.files.size - 20} 个")
        }
    }.trim()
}
