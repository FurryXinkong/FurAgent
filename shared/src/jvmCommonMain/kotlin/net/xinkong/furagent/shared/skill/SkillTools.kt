package net.xinkong.furagent.shared.skill

import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.describe
import org.json.JSONObject

/**
 * 自定义脚本工具（双端共用 2026-10-18）。
 *
 * 从桌面端 desktop.tools.SkillTools 抽到 shared。
 *
 * 设计
 *  - `pytool` 常驻：op=list / info / run / create / delete / config，负责管理脚本。
 *  - 每个脚本额外动态注册成一个独立工具 `pytool_<脚本名>`，AI 一眼看到有哪些脚本、
 *    参数是什么，可直接调用，不用先 list 再 run。
 *
 * 配置 每个脚本有自己的配置文件 scripts/<name>.config.json，
 * 存 enabled / timeout / values。op=config 读写它，运行时自动注入脚本。
 *
 * 确认弹窗 由端侧负责：本类只做协议层，不弹窗。端侧在调用 [execute] 前
 * 自行决定是否弹确认（桌面端 requireConfirmSkill，安卓端 ConfirmationBroker）。
 */
object SkillTools {

    data class ToolDef(
        val name: String,
        val displayName: String,
        val description: String,
        val paramsSchema: String
    )

    /** 常驻管理工具。 */
    val TOOLS: List<ToolDef> = listOf(
        ToolDef(
            name = "pytool",
            displayName = "Scripts",
            description = "Manage user custom Python scripts (stored under scripts/, one .py file per script)." +
                    "op=list list all scripts; op=info details (name); op=run execute (name + args); " +
                    "op=create create a script (name + description + params + code); op=delete delete (name); " +
                    "op=config read/write script config (name). Prefer values={\"key\":\"value\"} for writes; " +
                    "also accepts config={\"values\":{\"key\":\"value\"},\"enabled\":true,\"timeout\":30} or flat config={\"key\":\"value\"}. " +
                    "If no writable field can be parsed, the tool errors instead of silently doing nothing.\n\n" +
                    "[Environment] Phone ships numpy, pillow, beautifulsoup4, pyyaml (no requests; use urllib.request or built-in tools for network); runtime pip install is unavailable on phone. Desktop depends on system Python.\n\n" +
                    "[Important] Each script is also registered as its own tool (name like pytool_<script name>); call that tool directly instead of list + run.\n\n" +
                    "[Create] When the user asks for a script / new capability / a reusable workflow, use op=create with name (ASCII identifier), description, params (may be empty), and code. " +
                    "NAME/DESCRIPTION/PARAMS/TIMEOUT headers are generated automatically.\n" +
                    "Script contract: read one line of JSON args from stdin; write JSON to stdout: {\"ok\":true,\"result\":\"...\"} or {\"ok\":false,\"error\":\"...\"}. " +
                    "Use print(json.dumps(..., ensure_ascii=False)); never use interactive input().\n" +
                    "params format: {\"param\":{\"type\":\"string\",\"description\":\"...\",\"required\":true}}, type limited to string/integer/number/boolean.\n\n" +
                    "[Config] For long-lived values such as API keys or defaults, declare CONFIG items (same shape as params, plus secret:true and default). " +
                    "Normal config can be written with op=config. At runtime config is injected as args[\"_config\"] and env FURAGENT_SKILL_CONFIG; read args.get(\"_config\", {}) in the script (already decrypted).\n" +
                    "values and config.values are key-to-value maps; do not put keys at the top level of args (write values={\"signature\":\"xxx\"}, not args.signature). Writes are read back and verified.\n\n" +
                    "[Secrets - mandatory] secret:true items are user-specific credentials; the user must enter them manually under Scripts > Config: " +
                    "(1) never write secret values via op=config, write_file, file_op or execute_command; " +
                    "(2) never read .config.json under scripts/ with read_file (obfuscated, not plaintext); " +
                    "(3) never paste secrets into chat or script code/PARAMS/default; " +
                    "(4) on invalid_api_key / auth failure, do not rewrite config or recreate the script - tell the user to re-enter the key once under Scripts > Config; " +
                    "(5) when creating, always write a clear description for secret items or creation is rejected.\n" +
                    "After creating, test once with pytool(op=run) before telling the user how to use it.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["list","info","run","create","delete","config"]},"name":{"type":"string"},"args":{"type":"object"},"description":{"type":"string"},"params":{"type":"object"},"config":{"type":"object"},"values":{"type":"object"},"enabled":{"type":"boolean"},"code":{"type":"string"},"timeout":{"type":"integer"}},"required":["op"]}"""
        )
    )

    val NAMES: Set<String> = TOOLS.map { it.name }.toSet()

    fun displayName(name: String): String =
        TOOLS.firstOrNull { it.name == name }?.displayName ?: name

    /**
     * 动态生成每个脚本对应的独立工具。
     *
     * 工具名 = `pytool_<脚本名>`，参数 schema 直接来自脚本的 PARAMS。
     *
     * 异常保护 list() 会调 Python 解析脚本元数据。若 Python 运行时未就绪
     * （首次启动 Chaquopy 还在解压、或初始化失败），这里必须返回空列表，
     * 绝不能让异常冒到工具列表构建处——否则整个 tools 数组构建失败，
     * Agent 拿不到任何工具，表现为“工具全没了 / 回复异常”。
     */
    fun dynamicTools(): List<ToolDef> {
        return try {
            SkillStore.list()
                .filter { SkillStore.isEnabled(it.name) }
                .map { meta ->
                    ToolDef(
                        name = SkillStore.TOOL_PREFIX + meta.name,
                        displayName = "Script: ${meta.name}",
                        description = "[Skill] " + meta.toolDescription(),
                        paramsSchema = meta.paramsSchema()
                    )
                }
        } catch (e: Exception) {
            net.xinkong.furagent.shared.tools.ToolLogger.log(
                "Skill",
                "dynamicTools failed (Python not ready?): ${e.describe}"
            )
            emptyList()
        }
    }

    /** 判断某个工具名是否是动态脚本工具。 */
    fun isDynamicTool(name: String): Boolean = name.startsWith(SkillStore.TOOL_PREFIX)

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        // 动态脚本工具：pytool_<脚本名>
        if (isDynamicTool(name)) {
            val scriptName = name.removePrefix(SkillStore.TOOL_PREFIX)
            return doRunByName(scriptName, args)
        }
        if (name != "pytool") return null
        return when (args.optString("op", "").lowercase()) {
            "list" -> doList()
            "info" -> doInfo(args)
            "run" -> doRun(args)
            "create" -> doCreate(args)
            "delete" -> doDelete(args)
            "config" -> doConfig(args)
            else -> ToolResult.fail("op must be one of list / info / run / create / delete / config")
        }
    }

    /**
     * op=config：读 / 写脚本配置。
     *
     * 只传 name → 读配置（敏感项打码）。
     * 写入支持三种等价形式（后两种都接受，不再静默丢弃）：
     *   - values={"k":"v"}                          合并写入（推荐）
     *   - config={"values":{"k":"v"},"enabled":true} 整体写入
     *   - config={"k":"v"}                          扁平写法，兼容直觉
     * 另可单独传 enabled / timeout。
     *
     * 结构解析不出任何可写字段时直接返回失败，不再返回「已更新」；
     * 写入后回读校验，杜绝「提示成功但文件里 values 仍是 {}」。
     */
    private fun doConfig(args: JSONObject): ToolResult {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return ToolResult.fail("name is required")
        val meta = SkillStore.find(name)
            ?: return ToolResult.fail("Script not found: $name (use pytool(op=list) to see available scripts)")

        val hasWrite = args.has("config") || args.has("values") ||
                args.has("enabled") || args.has("timeout")
        if (!hasWrite) {
            return ToolResult.ok(renderConfig(meta, SkillStore.loadConfig(name)))
        }

        val cur = SkillStore.loadConfig(name)
        val values = cur.values.toMutableMap()
        var enabled = cur.enabled
        var timeout = cur.timeout
        val writtenKeys = mutableListOf<String>()

        if (args.has("config")) {
            val c = args.optJSONObject("config")
                ?: return ToolResult.fail(
                    "config must be a JSON object. Use config={\"values\":{\"key\":\"value\"}} " +
                            "or flat form config={\"key\":\"value\"}."
                )
            val nested = c.optJSONObject("values")
            if (nested != null) {
                nested.keys().forEach { k -> values[k] = nested.opt(k); writtenKeys.add(k) }
            } else {
                // 扁平写法：除保留字段外，其余键都当作配置值。
                c.keys().forEach { k ->
                    if (k != "enabled" && k != "timeout") {
                        values[k] = c.opt(k)
                        writtenKeys.add(k)
                    }
                }
            }
            if (c.has("enabled")) enabled = c.optBoolean("enabled", enabled)
            if (c.has("timeout") && !c.isNull("timeout")) {
                timeout = c.optInt("timeout", 0).takeIf { it > 0 }?.coerceIn(1, 3600)
            }
        } else {
            if (args.has("values")) {
                val v = args.optJSONObject("values")
                    ?: return ToolResult.fail(
                        "values must be a JSON object, e.g. values={\"key\":\"value\"}."
                    )
                v.keys().forEach { k -> values[k] = v.opt(k); writtenKeys.add(k) }
            }
            if (args.has("enabled")) enabled = args.optBoolean("enabled", enabled)
            if (args.has("timeout")) {
                timeout = args.optInt("timeout", 0).takeIf { it > 0 }?.coerceIn(1, 3600)
            }
        }

        // 只改 enabled / timeout 也是合法写入；其余情况必须有实际配置值。
        val metaOnly = writtenKeys.isEmpty() &&
                (args.has("enabled") || args.has("timeout") ||
                        args.optJSONObject("config")?.has("enabled") == true ||
                        args.optJSONObject("config")?.has("timeout") == true)
        if (writtenKeys.isEmpty() && !metaOnly) {
            return ToolResult.fail(
                "No config value parsed; nothing changed. Use one of:\n" +
                        "  values={\"key\":\"value\"}\n" +
                        "  config={\"values\":{\"key\":\"value\"}}\n" +
                        "  config={\"key\":\"value\"} (flat form)"
            )
        }

        // 安全：敏感项（secret=true）只能由用户在 UI 里填，AI 不得覆盖。
        val rejected = writtenKeys.filter { meta.configSpec[it]?.secret == true }
        if (rejected.isNotEmpty()) {
            return ToolResult.fail(
                "Refused to write secret config items: ${rejected.joinToString(", ")}\n\n" +
                        "These items are secret:true and can only be entered manually by the user under Scripts > Config. " +
                        "Do not retry, do not edit the config file with write_file/file_op, do not ask the user to paste the secret into chat; " +
                        "on auth failure just tell the user to re-enter it once in the Config page."
            )
        }

        val newCfg = SkillConfig(enabled = enabled, timeout = timeout, values = values)
        val err = SkillStore.saveConfig(name, newCfg)
        if (err != null) return ToolResult.fail(err)

        // 回读校验：确认值真的落盘，避免「返回成功但 values 仍为 {}」的静默失败。
        val saved = SkillStore.loadConfig(name)
        // JSONObject 会把整数统一成 Integer/Long，直接 toString 比较可能把 1 与 1.0
        // 误判为「未写入」；数值按 Double 比较，其余按字符串比较。
        val lost = writtenKeys.filter { k ->
            val expected = values[k]
            val actual = saved.values[k]
            when {
                expected == null -> actual != null
                actual == null -> true
                expected is Number && actual is Number ->
                    expected.toDouble() != actual.toDouble()
                else -> expected.toString() != actual.toString()
            }
        }
        if (lost.isNotEmpty()) {
            return ToolResult.fail(
                "Config write verification failed; these items did not persist: ${lost.joinToString(", ")}. " +
                        "Check that the config file is writable, or retry with the values= argument."
            )
        }
        return ToolResult.ok(
            "Updated config for script $name (${writtenKeys.size} items written: ${writtenKeys.joinToString(", ")}).\n\n" +
                    renderConfig(meta, saved)
        )
    }

    /** 渲染配置给 AI 看（敏感项打码）。 */
    private fun renderConfig(meta: SkillMeta, cfg: SkillConfig): String {
        val sb = StringBuilder()
        sb.append("Script: ").append(meta.name).append("\n")
        sb.append("Enabled: ").append(if (cfg.enabled) "yes" else "no").append("\n")
        sb.append("Timeout: ")
            .append(cfg.timeout?.let { "$it s (config override)" } ?: "${meta.timeout} s (script default)")
            .append("\n")
        // 不暴露配置文件路径：避免引导 AI 去 read_file 读 scripts/ 下的文件。
        // 密钥已加密，但没必要给 AI 指路。
        if (meta.configSpec.isEmpty() && cfg.values.isEmpty()) {
            sb.append("Config items: none (no CONFIG declared in the script header)")
            return sb.toString()
        }
        sb.append("Config items:\n")
        val keys = LinkedHashSet<String>().apply {
            addAll(meta.configSpec.keys)
            addAll(cfg.values.keys)
        }
        keys.forEach { k ->
            val spec = meta.configSpec[k]
            val v = cfg.valueOf(k, meta.configSpec)
            sb.append("  - ").append(k)
            if (spec != null) {
                sb.append("（").append(spec.type)
                if (spec.secret) sb.append(", secret")
                sb.append("）")
                if (spec.description.isNotBlank()) sb.append("：").append(spec.description)
            }
            sb.append("\n    current value: ")
            sb.append(
                when {
                    v == null -> "(not set)"
                    spec?.secret == true -> maskSecret(v.toString())
                    else -> v.toString()
                }
            )
            sb.append("\n")
        }
        return sb.toString().trim()
    }

    /** 敏感值打码：只留前 4 后 4。UI 与工具描述共用。 */
    fun maskSecret(s: String): String {
        if (s.length <= 8) return "****"
        return s.take(4) + "****" + s.takeLast(4)
    }

    private fun doList(): ToolResult {
        val skills = SkillStore.list()
        val broken = SkillStore.listBroken()

        if (skills.isEmpty()) {
            val sb = StringBuilder("No custom scripts available.\n\n")
            sb.append("Scripts dir: ${SkillStore.scriptsDir().absolutePath}/\n")
            // 如果目录里有 .py 但解析失败，必须告诉 AI，
            // 否则表现为“create 成功但 list 为空”，极难排查。
            if (broken.isNotEmpty()) {
                sb.append("\n[Note] ${broken.size} .py files in the directory failed to parse:\n")
                broken.forEach { b ->
                    sb.append("  - ${b.fileName}：${b.reason}\n")
                }
                sb.append("\nUsually the Python runtime is not ready or the script has a syntax error. Report the errors above to the user.")
            } else {
                sb.append("One .py file per script; metadata lives in the file header (NAME / DESCRIPTION / PARAMS / TIMEOUT).\n")
                sb.append("Create one with pytool(op=create), or let the user place the file manually.")
            }
            return ToolResult.ok(sb.toString().trim())
        }
        val sb = StringBuilder("${skills.size} custom scripts:\n")
        skills.forEach { s ->
            val cfg = SkillStore.loadConfig(s.name)
            sb.append("\n- ").append(s.name)
            sb.append(" (tool: ").append(SkillStore.TOOL_PREFIX).append(s.name).append(")")
            if (!cfg.enabled) sb.append(" [disabled]")
            if (s.description.isNotBlank()) sb.append("：").append(s.description)
            if (s.params.isNotEmpty()) {
                sb.append("\n  params: ").append(s.params.keys.joinToString(", "))
            }
            if (s.configSpec.isNotEmpty()) {
                sb.append("\n  config: ").append(s.configSpec.keys.joinToString(", "))
            }
        }
        return ToolResult.ok(sb.toString())
    }

    private fun doInfo(args: JSONObject): ToolResult {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return ToolResult.fail("name is required")
        val meta = SkillStore.find(name)
            ?: return ToolResult.fail("Script not found: $name (use pytool(op=list) to see available scripts)")

        val sb = StringBuilder()
        sb.append("Name: ").append(meta.name).append("\n")
        sb.append("Description: ").append(meta.description.ifBlank { "(none)" }).append("\n")
        sb.append("File: ").append(meta.file.absolutePath).append("\n")
        sb.append("Tool: ").append(SkillStore.TOOL_PREFIX).append(meta.name).append("\n")
        val cfg = SkillStore.loadConfig(name)
        sb.append("Enabled: ").append(if (cfg.enabled) "yes" else "no (tool hidden from AI)").append("\n")
        sb.append("Timeout: ").append(SkillStore.effectiveTimeout(meta, cfg)).append(" s\n")
        if (meta.params.isEmpty()) {
            sb.append("Params: none\n")
        } else {
            sb.append("Params:\n")
            meta.params.forEach { (k, p) ->
                sb.append("  - ").append(k)
                sb.append("（").append(p.type)
                if (p.required) sb.append(", required")
                sb.append("）")
                if (p.description.isNotBlank()) sb.append("：").append(p.description)
                sb.append("\n")
            }
        }
        if (meta.configSpec.isNotEmpty()) {
            sb.append("Config items (secret items are user-only; AI cannot write them):\n")
            meta.configSpec.forEach { (k, c) ->
                sb.append("  - ").append(k).append("（").append(c.type)
                if (c.secret) sb.append(", secret")
                sb.append("）")
                if (c.description.isNotBlank()) sb.append("：").append(c.description)
                sb.append("\n")
            }
        }
        return ToolResult.ok(sb.toString().trim())
    }

    private fun doCreate(args: JSONObject): ToolResult {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return ToolResult.fail("name is required")
        val description = args.optString("description", "").trim()
        val code = args.optString("code", "")
        if (code.isBlank()) return ToolResult.fail("code is required (the script body)")
        val params = args.optJSONObject("params")
        val config = args.optJSONObject("config")
        val timeout = args.optInt("timeout", 60)

        val err = SkillStore.create(name, description, params, timeout, code, config)
        return if (err == null) {
            ToolResult.ok(
                "Created script $name.\n" +
                        "File: ${SkillStore.scriptsDir().absolutePath}/$name.py\n" +
                        "Tool: ${SkillStore.TOOL_PREFIX}$name\n\n" +
                        "Test once with pytool(op=run, name=\"$name\", args={...})."
            )
        } else {
            ToolResult.fail(err)
        }
    }

    private fun doDelete(args: JSONObject): ToolResult {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return ToolResult.fail("name is required")
        val err = SkillStore.delete(name)
        return if (err == null) ToolResult.ok("Deleted script $name")
        else ToolResult.fail(err)
    }

    private suspend fun doRun(args: JSONObject): ToolResult {
        val name = args.optString("name", "").trim()
        if (name.isBlank()) return ToolResult.fail("name is required")
        val scriptArgs = args.optJSONObject("args") ?: JSONObject()
        return doRunByName(name, scriptArgs)
    }

    /** 执行脚本。args 直接就是脚本参数对象（动态工具调用时）。 */
    suspend fun doRunByName(name: String, scriptArgs: JSONObject): ToolResult {
        val meta = SkillStore.find(name)
            ?: return ToolResult.fail("Script not found: $name (use pytool(op=list) to see available scripts)")

        val cfg = SkillStore.loadConfig(name)
        // 禁用必须是执行闸门，而不只影响工具列表可见性——否则 AI 记得工具名仍能跑禁用脚本。
        if (!cfg.enabled) return ToolResult.fail("Script is disabled: $name (enable it in Settings before running)")

        // 必填参数校验：不仅要看 key 存在，还要看值非空。
        // 传 "" 或 JSONObject.NULL 时 has() 为 true，此前会放过，脚本收到空值。
        val missing = meta.params.filter { (k, p) ->
            p.required && scriptArgs.opt(k).let { v -> v == null || v == JSONObject.NULL || v.toString().isBlank() }
        }.keys
        if (missing.isNotEmpty()) {
            return ToolResult.fail("Missing required params: ${missing.joinToString(", ")}")
        }

        val timeout = SkillStore.effectiveTimeout(meta, cfg)

        return SkillStore.rt().runScript(meta, scriptArgs, cfg, timeout)
    }
}
