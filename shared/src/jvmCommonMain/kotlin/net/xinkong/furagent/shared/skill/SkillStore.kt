package net.xinkong.furagent.shared.skill

import net.xinkong.furagent.shared.util.describe

import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.tools.ToolLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 自定义脚本（Skill）存储与管理（双端共用 2026-10-18）。
 *
 * 从桌面端 desktop.data.SkillStore 抽到 shared。所有"跑 Python"的动作
 * 委托给注入的 [SkillRuntime]，本类只负责脚本格式、元数据、配置、文件管理。
 *
 * 使用前必须先 [install] 注册运行时（两端 App 启动时各注册一次）。
 */
object SkillStore {

    /** 目录化布局：每个 skill 是 skills/<name>/{config.json, main.py, skill.md}。 */
    private const val EXT = ".py" // 保留给 listBroken 的旧文件识别，新格式用 SkillLayout

    /** 工具名前缀：每个脚本注册成 `pytool_<name>`。 */
    const val TOOL_PREFIX = net.xinkong.furagent.shared.tools.ToolPrefixes.PYTOOL

    /** 脚本名合法字符（用于工具名，必须安全）。 */
    private val NAME_RE = Regex("^[A-Za-z0-9_\\-]+$")

    @Volatile
    private var runtime: SkillRuntime? = null

    // list() 缓存：脚本目录内所有 .py 的 (name, mtime, size) 拼成缓存键。
    // 桌面端每次 list() 对每个 .py 起一个 Python 进程做 AST 解析（20 个脚本 = 20 次进程启动），
    // dynamicTools() 每轮 Agent 循环都调 list()，不缓存的话每轮请求都有 20 次进程启动开销。
    // 缓存失效条件：任何一个 .py 的 name/mtime/size 变化，或新增/删除脚本。
    @Volatile
    private var cachedList: List<SkillMeta>? = null
    @Volatile
    private var cachedListKey: String = ""

    /** 注册脚本运行时（两端 App 启动时各调一次）。 */
    fun install(rt: SkillRuntime) {
        runtime = rt
    }

    /** 取当前运行时（同包内 SkillTools 也用）。未安装时抛错。 */
    internal fun rt(): SkillRuntime =
        runtime ?: error("SkillStore 未安装 SkillRuntime，请先在 App 启动时调用 SkillStore.install(...)")

    /** 脚本目录。 */
    fun scriptsDir(): File = rt().scriptsDir()

    /** 执行脚本的公开委托（供启动项等非工具链路调用，避免外部直接碰 internal rt()）。 */
    suspend fun runScript(
        meta: SkillMeta,
        args: org.json.JSONObject,
        cfg: SkillConfig,
        timeout: Int
    ): net.xinkong.furagent.shared.tools.ToolResult = rt().runScript(meta, args, cfg, timeout)

    /**
     * 临时执行一段 Python 代码（不落盘）。
     *
     * 转发给当前运行时；平台不支持时返回失败。
     */
    suspend fun execCode(
        code: String,
        args: org.json.JSONObject,
        workDir: String,
        timeout: Int
    ): net.xinkong.furagent.shared.tools.ToolResult = rt().execCode(code, args, workDir, timeout)

    // 列表 / 查找 / 解析

    /** 列出所有有效脚本。解析失败的会被跳过并记日志。
     *
     * 异常保护 运行时未安装 / Python 未就绪时返回空列表，不抛异常。
     * 工具列表构建、UI 列表都依赖这个方法，绝不能让它把上层拖崩。
     */
    fun list(): List<SkillMeta> {
        return try {
            val dirs = SkillLayout.listDirs(scriptsDir())
            // 缓存键：config.json / main.py / skill.md 的 (name, mtime, size)。
            // 任何一个变化都会让 key 不同，自动失效。
            val cacheKey = dirs.joinToString("|") { d ->
                listOf(SkillLayout.CONFIG_FILE, SkillLayout.MAIN_FILE, SkillLayout.DOC_FILE)
                    .map { n -> File(d, n) }
                    .joinToString(",") { f -> "${f.name}:${if (f.exists()) f.lastModified() else 0}:${if (f.exists()) f.length() else 0}" }
            }
            val cached = cachedList
            if (cached != null && cachedListKey == cacheKey) return cached
            val out = mutableListOf<SkillMeta>()
            for (d in dirs) {
                val meta = loadFrom(d)
                if (meta != null) out.add(meta)
            }
            val result = out.sortedBy { it.name }
            cachedList = result
            cachedListKey = cacheKey
            result
        } catch (e: Exception) {
            ToolLogger.log("Skill", "list 失败：${e.describe}")
            emptyList()
        }
    }

    /** 按名称查找。 */
    fun find(name: String): SkillMeta? = list().firstOrNull { it.name == name }

    /** 列出所有加载失败的脚本文件。 */
    fun listBroken(): List<BrokenSkill> {
        return try {
            val root = scriptsDir()
            val files = root.listFiles { f -> f.isFile && f.name.endsWith(EXT, ignoreCase = true) }
                ?: return emptyList()
            val out = mutableListOf<BrokenSkill>()
            for (f in files) {
                val reason = diagnose(f) ?: continue
                out.add(BrokenSkill(f.name, reason, f))
            }
            out.sortedBy { it.fileName }
        } catch (e: Exception) {
            ToolLogger.log("Skill", "listBroken 失败：${e.describe}")
            emptyList()
        }
    }

    /** 检查一个脚本文件为何无法加载。能正常加载时返回 null。 */
    private fun diagnose(file: File): String? {
        val parsed = rt().parseMeta(file) ?: return "解析失败（Python 语法错误或无法读取）"
        if (parsed.optBoolean("ok", false).not()) {
            return parsed.optString("error", "解析失败")
        }
        return null
    }

    /** 从某个脚本文件读取元数据。 */
    /** 从 skill 目录加载元数据（config.json 是声明的单一真相源）。 */
    fun loadFrom(dir: File): SkillMeta? {
        val cfgFile = File(dir, SkillLayout.CONFIG_FILE)
        val decl = SkillLayout.parseDeclaration(cfgFile)
        if (decl == null) {
            ToolLogger.log("Skill", "跳过 ${dir.name}：config.json 解析失败")
            return null
        }
        val mainFile = File(dir, SkillLayout.MAIN_FILE)
        if (!mainFile.isFile) {
            ToolLogger.log("Skill", "跳过 ${dir.name}：缺少 main.py")
            return null
        }
        val params = mutableMapOf<String, SkillParam>()
        decl.params?.let { pObj ->
            pObj.keys().forEach { k ->
                val p = pObj.optJSONObject(k) ?: return@forEach
                val type = p.optString("type", "string")
                    .takeIf { it in listOf("string", "integer", "number", "boolean") }
                    ?: "string"
                params[k] = SkillParam(type, p.optString("description", ""), p.optBoolean("required", false))
            }
        }
        val configSpec = mutableMapOf<String, SkillConfigParam>()
        decl.config?.let { cObj ->
            cObj.keys().forEach { k ->
                val c = cObj.optJSONObject(k) ?: return@forEach
                val type = c.optString("type", "string")
                    .takeIf { it in listOf("string", "integer", "number", "boolean") }
                    ?: "string"
                configSpec[k] = SkillConfigParam(
                    type, c.optString("description", ""), c.optBoolean("secret", false),
                    if (c.has("default")) c.opt("default") else null
                )
            }
        }
        return SkillMeta(
            name = decl.name,
            description = decl.description,
            timeout = decl.timeout,
            params = params,
            configSpec = configSpec,
            file = mainFile
        )
    }

    // 脚本配置（scripts/<name>.config.json）

    /** 某个脚本的配置文件。 */
    fun configFile(name: String): File = SkillLayout.config(scriptsDir(), name)

    /** skill.md 教程文件。 */
    fun docFile(name: String): File = SkillLayout.doc(scriptsDir(), name)

    /** 读取 skill.md 教程（给 UI 与工具描述用）。 */
    fun readDoc(name: String): String = SkillLayout.readDoc(scriptsDir(), name)

    /** 保存 skill.md 教程。返回 null 表示成功。 */
    fun saveDoc(name: String, text: String): String? = try {
        val f = docFile(name)
        f.parentFile?.mkdirs()
        f.writeText(text, Charsets.UTF_8)
        cachedList = null
        null
    } catch (e: Exception) {
        "保存教程失败：${e.describe}"
    }


    /** 读脚本配置。文件不存在 / 损坏时返回默认配置（enabled=true）。 */
    fun loadConfig(name: String): SkillConfig {
        val f = configFile(name)
        if (!f.exists()) return SkillConfig()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val values = mutableMapOf<String, Any?>()
            // 不再靠 find(name)?.configSpec 判断「哪些项要解密」：
            // find() 要启动 Python 进程做 AST 解析，Python 未就绪 / 脚本语法错 /
            // 解析超时 / 脚本正被改写时都会返回 null，此时 spec 为空，磁盘上的
            // 混淆串被原样当明文读出来，最终注入 _config 后接口报 invalid_api_key。
            //
            // deobfuscate 对明文幂等、且能解开历史遗留的多层嵌套，因此对所有
            // 字符串值统一走一次解密是安全且必要的：声明丢失也能还原。
            o.optJSONObject("values")?.let { v ->
                v.keys().forEach { k ->
                    val raw = v.opt(k)
                    values[k] = if (raw is String) (SecretCodec.decryptOrNull(raw) ?: "") else raw
                }
            }
            SkillConfig(
                enabled = o.optBoolean("enabled", true),
                timeout = if (o.has("timeout") && !o.isNull("timeout")) {
                    o.optInt("timeout", 0).takeIf { it > 0 }?.coerceIn(1, 3600)
                } else null,
                values = values
            )
        } catch (e: Exception) {
            ToolLogger.log("Skill", "读取配置失败 ${f.name}：${e.describe}")
            SkillConfig()
        }
    }

    /**
     * 写脚本配置。返回 null 表示成功，否则是错误原因。
     *
     * 敏感项清单同时写进配置文件的 "_secret_keys" 字段：脚本元数据解析失败时
     * 也能知道哪些项要加密，避免「这次加密、下次不加密」的不对称嵌套。
     * [SecretCodec.obfuscate] 自身已做归一化，传进密文也只会存一层。
     */
    fun saveConfig(name: String, config: SkillConfig): String? {
        return try {
            val spec = find(name)?.configSpec ?: emptyMap()
            val secretKeys = LinkedHashSet<String>()
            // 1) 沿用配置文件里已记录的敏感项（脚本暂时解析不出来时靠它兜底）
            try {
                val old = configFile(name)
                if (old.exists()) {
                    val arr = JSONObject(old.readText(Charsets.UTF_8)).optJSONArray("_secret_keys")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val k = arr.optString(i, "").trim()
                            if (k.isNotBlank()) secretKeys.add(k)
                        }
                    }
                }
            } catch (_: Exception) {
                // 旧文件损坏就忽略，下面用声明补齐
            }
            // 2) 合并脚本头 CONFIG 里声明的 secret:true
            spec.forEach { (k, p) -> if (p.secret) secretKeys.add(k) }

            val o = JSONObject().apply {
                put("enabled", config.enabled)
                if (config.timeout != null) put("timeout", config.timeout.coerceIn(1, 3600))
                if (secretKeys.isNotEmpty()) {
                    put("_secret_keys", JSONArray().apply { secretKeys.forEach { put(it) } })
                }
                put("values", JSONObject().apply {
                    config.values.forEach { (k, v) ->
                        if (k == "_secret_keys") return@forEach
                        if (v == null) {
                            put(k, JSONObject.NULL)
                        } else if (k in secretKeys) {
                            put(k, SecretCodec.obfuscate(v.toString()))
                        } else {
                            put(k, v)
                        }
                    }
                })
            }
            val f = configFile(name)
            f.parentFile?.mkdirs()
            f.writeText(o.toString(2), Charsets.UTF_8)
            ToolLogger.log("Skill", "已保存脚本配置 $name：${f.absolutePath}")
            null
        } catch (e: Exception) {
            val msg = "保存配置失败：${e.describe}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /** 删除脚本配置（脚本被删时一起清掉）。 */
    fun deleteConfig(name: String) {
        try {
            val f = configFile(name)
            if (f.exists()) f.delete()
        } catch (e: Exception) {
            ToolLogger.log("Skill", "删除配置失败 $name：${e.message}")
        }
    }

    /** 脚本是否启用（读配置文件，缺省启用）。 */
    fun isEnabled(name: String): Boolean = loadConfig(name).enabled

    /** 实际生效的超时秒数（配置覆盖 > 脚本头部 TIMEOUT）。 */
    fun effectiveTimeout(meta: SkillMeta, config: SkillConfig): Int =
        config.timeout ?: meta.timeout

    /**
     * 把配置值转成注入脚本的 JSON 对象。
     *
     * 这里是注入前的最后一道关卡：无论上游因何故拿到了混淆串（脚本元数据
     * 解析失败 / 历史坏数据 / AI 直接改过配置文件），都在这里解成明文，
     * 保证脚本从 _config / FURAGENT_SKILL_CONFIG 拿到的一定能用。
     * 未填的项用声明里的默认值补齐。
     */
    fun configValuesJson(meta: SkillMeta, config: SkillConfig): JSONObject {
        val o = JSONObject()
        fun putPlain(k: String, v: Any?) {
            if (v == null) return
            o.put(k, if (v is String) (SecretCodec.decryptOrNull(v) ?: "") else v)
        }
        meta.configSpec.forEach { (k, spec) ->
            val v = config.valueOf(k, meta.configSpec)
            if (v != null) putPlain(k, v) else if (spec.default != null) putPlain(k, spec.default)
        }
        // 配置里声明之外的多余项也带上（用户/AI 手动加的）
        config.values.forEach { (k, v) -> if (!o.has(k) && v != null) putPlain(k, v) }
        return o
    }

    // 创建 / 删除

    /**
     * 创建一个脚本文件。
     *
     * @param name 脚本名（= 文件名，不含 .py）。必须匹配 [A-Za-z0-9_-]+
     * @param description 给 AI 看的说明
     * @param params 参数定义（JSON 对象，可为空）
     * @param timeout 超时秒数
     * @param code 脚本主体代码（不含头部元数据变量，由本方法拼装）
     * @return 成功返回 null，失败返回原因
     */
    fun create(
        name: String,
        description: String,
        params: JSONObject?,
        timeout: Int,
        code: String,
        config: JSONObject? = null
    ): String? {
        val n = name.trim()
        if (n.isBlank()) return "脚本名不能为空"
        if (!NAME_RE.matches(n)) return "脚本名只能包含字母、数字、下划线、连字符：$n"

        // 密钥注册校验：声明了 secret:true 的配置项，必须写清楚 description，
        // 否则用户在自定义脚本页看到的是一个没有说明的密码框，不知道该填什么。
        // 这是「导入前必须注册 config」的强制点：AI 不能随手声明一个 secret 项。
        config?.let { c ->
            c.keys().forEach { k ->
                val item = c.optJSONObject(k) ?: return@forEach
                if (item.optBoolean("secret", false)) {
                    val desc = item.optString("description", "").trim()
                    if (desc.isBlank()) {
                        return "配置项 $k 声明了 secret:true，但缺少 description。" +
                                "敏感项必须说明用途（如「GitHub Personal Access Token」），" +
                                "否则用户不知道该填什么密钥。"
                    }
                }
            }
        }

        val dir = SkillLayout.dir(scriptsDir(), n)
        if (dir.exists()) return "技能已存在：$n（如需修改请先删除，或换个名字）"

        return try {
            dir.mkdirs()
            // config.json：声明的单一真相源
            File(dir, SkillLayout.CONFIG_FILE).writeText(
                SkillLayout.configTemplate(n, description, params, config, timeout), Charsets.UTF_8
            )
            // main.py：纯执行代码
            File(dir, SkillLayout.MAIN_FILE).writeText(code.trimStart('\n', '\r') + "\n", Charsets.UTF_8)
            // skill.md：使用教程
            File(dir, SkillLayout.DOC_FILE).writeText(SkillLayout.docTemplate(n, description), Charsets.UTF_8)
            cachedList = null
            ToolLogger.log("Skill", "已创建技能 $n：${dir.absolutePath}")
            null
        } catch (e: Exception) {
            val msg = "创建技能失败：${e.describe}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /**
     * 删除一个脚本文件。
     *
     * @return 成功返回 null，失败返回原因
     */
    fun delete(name: String): String? {
        val dir = SkillLayout.dir(scriptsDir(), name)
        if (!dir.isDirectory) return "技能不存在：$name"
        val err = deleteFile(dir, name)
        if (err == null) cachedList = null
        return err
    }

    /** 删除一个加载失败的脚本文件。 */
    fun deleteBroken(fileName: String): String? {
        val b = listBroken().firstOrNull { it.fileName == fileName }
            ?: return "文件不存在或已可正常加载：$fileName"
        return deleteFile(b.file, fileName)
    }

    private fun deleteFile(target: File, label: String): String? {
        val root = scriptsDir().canonicalFile
        val t = target.canonicalFile
        if (t == root || !t.path.startsWith(root.path + File.separator)) {
            ToolLogger.log("Skill", "拒绝删除 ${t.absolutePath}：不在脚本目录内")
            return "拒绝删除：文件不在脚本目录内"
        }
        return try {
            val ok = if (t.isDirectory) t.deleteRecursively() else t.delete()
            if (!ok) {
                val msg = "删除失败（可能被占用或无权限）：${t.absolutePath}"
                ToolLogger.log("Skill", msg)
                msg
            } else {
                ToolLogger.log("Skill", "已删除技能 $label：${t.absolutePath}")
                null
            }
        } catch (e: Exception) {
            val msg = "删除 $label 失败：${e.describe}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /**
     * 自动迁移旧格式脚本到目录化 skill。
     *
     * 旧格式：`scripts/<name>.py`（头部含 NAME/DESCRIPTION/PARAMS/CONFIG/TIMEOUT）
     *          + `scripts/<name>.config.json`（可选）
     * 新格式：`skills/<name>/{config.json, main.py, skill.md}`
     *
     * 迁移策略：解析旧头部元数据 → 写入新目录三文件 → 成功后删除旧文件。
     * 单个脚本失败不影响其他脚本，全部记日志。已迁移过的（新目录存在）跳过。
     */
    fun migrateLegacy(): Int {
        val root = scriptsDir()
        val legacy = root.listFiles { f -> f.isFile && f.name.endsWith(".py", ignoreCase = true) }
            ?: return 0
        var migrated = 0
        for (py in legacy) {
            try {
                val name = py.nameWithoutExtension
                if (name == "_skill_parser" || name == "skill_parser") continue
                val targetDir = SkillLayout.dir(root, name)
                if (targetDir.exists()) continue // 已迁移
                val parsed = rt().parseMeta(py)
                if (parsed == null || !parsed.optBoolean("ok", false)) {
                    ToolLogger.log("Skill", "迁移跳过 $name：旧脚本解析失败")
                    continue
                }
                val meta = parsed.optJSONObject("meta") ?: JSONObject()
                val description = meta.optString("DESCRIPTION", "").trim()
                val timeout = meta.optInt("TIMEOUT", 60).coerceIn(1, 3600)
                val params = meta.optJSONObject("PARAMS") ?: JSONObject()
                val configSpec = meta.optJSONObject("CONFIG") ?: JSONObject()

                targetDir.mkdirs()
                File(targetDir, SkillLayout.CONFIG_FILE).writeText(
                    SkillLayout.configTemplate(name, description, params, configSpec, timeout), Charsets.UTF_8
                )
                // main.py：去掉头部的元数据赋值行，保留其余代码。
                val code = stripLegacyHeader(py.readText(Charsets.UTF_8))
                File(targetDir, SkillLayout.MAIN_FILE).writeText(code, Charsets.UTF_8)
                File(targetDir, SkillLayout.DOC_FILE).writeText(
                    SkillLayout.docTemplate(name, description), Charsets.UTF_8
                )
                // 旧配置文件的值迁移到新 config.json 的 settings.values
                val oldCfg = File(root, "$name.config.json")
                if (oldCfg.isFile) migrateLegacyConfig(oldCfg, File(targetDir, SkillLayout.CONFIG_FILE))

                py.delete()
                oldCfg.delete()
                migrated++
                ToolLogger.log("Skill", "已迁移旧脚本 $name → ${targetDir.absolutePath}")
            } catch (e: Exception) {
                ToolLogger.log("Skill", "迁移 ${py.name} 失败：${e.describe}")
            }
        }
        if (migrated > 0) cachedList = null
        return migrated
    }

    /** 去掉旧 .py 头部的 NAME/DESCRIPTION/PARAMS/CONFIG/TIMEOUT 赋值（含多行括号）。 */
    private fun stripLegacyHeader(src: String): String {
        val lines = src.lines().toMutableList()
        val keys = setOf("NAME", "DESCRIPTION", "PARAMS", "CONFIG", "TIMEOUT")
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val assigned = keys.any { k -> line.trimStart().startsWith(k + " ") || line.trimStart().startsWith(k + "=") }
            if (assigned) {
                lines.removeAt(i)
                // 若该行以 ( 或 { 开头未闭合，继续删到闭合行
                var depth = line.count { it == '(' } + line.count { it == '{' } - line.count { it == ')' } - line.count { it == '}' }
                while (depth > 0 && i < lines.size) {
                    val next = lines.removeAt(i)
                    depth += next.count { it == '(' } + next.count { it == '{' } - next.count { it == ')' } - next.count { it == '}' }
                }
            } else i++
        }
        return lines.joinToString("\n").trimStart('\n', '\r')
    }

    /** 把旧 config.json 的 values/enabled/timeout 合并进新 config.json（平铺结构）。 */
    private fun migrateLegacyConfig(old: File, target: File) {
        try {
            val o = JSONObject(old.readText(Charsets.UTF_8))
            val t = JSONObject(target.readText(Charsets.UTF_8))
            t.put("enabled", o.optBoolean("enabled", true))
            if (o.has("timeout") && !o.isNull("timeout")) t.put("timeout", o.opt("timeout"))
            o.optJSONObject("values")?.let { t.put("values", it) }
            if (o.has("_secret_keys")) t.put("_secret_keys", o.optJSONArray("_secret_keys"))
            target.writeText(t.toString(2), Charsets.UTF_8)
        } catch (e: Exception) {
            ToolLogger.log("Skill", "迁移配置失败：${e.describe}")
        }
    }

    /**
     * 手动创建一个示例脚本（用户主动触发，便于学习脚本格式）。
     *
     * 示例脚本同时是「编写规范说明书」：头部注释分八节讲清楚文件位置、元数据、
     * PARAMS/CONFIG 格式、运行时怎么拿参数和配置、怎么返回结果、必须遵守的约定、调试方法。
     */
    fun createExample(): String? {
        val dir = SkillLayout.dir(scriptsDir(), "example_hello")
        if (dir.exists()) return "示例技能已存在：${dir.absolutePath}"
        return try {
            dir.mkdirs()
            File(dir, SkillLayout.CONFIG_FILE).writeText(SkillLayout.exampleConfig(), Charsets.UTF_8)
            File(dir, SkillLayout.MAIN_FILE).writeText(SkillLayout.exampleMain(), Charsets.UTF_8)
            File(dir, SkillLayout.DOC_FILE).writeText(SkillLayout.exampleDoc(), Charsets.UTF_8)
            cachedList = null
            ToolLogger.log("Skill", "已创建示例技能：${dir.absolutePath}")
            null
        } catch (e: Exception) {
            val msg = "创建示例技能失败：${e.describe}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /** 确保脚本目录存在，并在为空时写入示例脚本。 */
    fun ensureExample() {
        try {
            migrateLegacy()
            val root = scriptsDir()
            if (SkillLayout.listDirs(root).isNotEmpty()) return
            createExample()
        } catch (e: Exception) {
            ToolLogger.log("Skill", "创建示例脚本失败：${e.message}")
        }
    }

    // Python 字面量序列化

    /** 把字符串转成 Python 字符串字面量（用 JSON 转义，兼容）。 */
    private fun pyStr(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        sb.append("\"")
        return sb.toString()
    }

    /** 把 JSON 值转成 Python 字面量（True/False/None 与 Python 一致）。 */
    private fun pyLiteral(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "None"
        is Boolean -> if (v) "True" else "False"
        is Int, is Long, is Double, is Float -> v.toString()
        is String -> pyStr(v)
        is JSONObject -> {
            val parts = mutableListOf<String>()
            val it = v.keys()
            while (it.hasNext()) {
                val k = it.next()
                parts.add("${pyStr(k)}: ${pyLiteral(v.opt(k))}")
            }
            "{${parts.joinToString(", ")}}"
        }
        is org.json.JSONArray -> {
            val parts = (0 until v.length()).map { i -> pyLiteral(v.opt(i)) }
            "[${parts.joinToString(", ")}]"
        }
        else -> pyStr(v.toString())
    }

}
