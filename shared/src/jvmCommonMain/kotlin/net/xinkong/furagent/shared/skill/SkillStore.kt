package net.xinkong.furagent.shared.skill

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

    /** 脚本文件扩展名。 */
    private const val EXT = ".py"

    /** 工具名前缀：每个脚本注册成 `pytool_<name>`。 */
    const val TOOL_PREFIX = "pytool_"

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
            val root = scriptsDir()
            val files = root.listFiles { f -> f.isFile && f.name.endsWith(EXT, ignoreCase = true) }
                ?: return emptyList()
            // 缓存键：所有 .py 的 (name, mtime, size) 拼接。任何一个变化（编辑/新增/删除）
            // 都会让 key 不同，自动失效。saveConfig 改的是 .config.json 不动 .py，不影响缓存。
            val cacheKey = files.joinToString("|") { "${it.name}:${it.lastModified()}:${it.length()}" }
            val cached = cachedList
            if (cached != null && cachedListKey == cacheKey) return cached
            val out = mutableListOf<SkillMeta>()
            for (f in files) {
                val meta = loadFrom(f)
                if (meta != null) out.add(meta)
            }
            val result = out.sortedBy { it.name }
            cachedList = result
            cachedListKey = cacheKey
            result
        } catch (e: Exception) {
            // 用 Exception 而非 Throwable：Throwable 会吞 OutOfMemoryError /
            // StackOverflowError，让 JVM 处于不确定状态。
            ToolLogger.log("Skill", "list 失败：${e.javaClass.simpleName}: ${e.message}")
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
            ToolLogger.log("Skill", "listBroken 失败：${e.javaClass.simpleName}: ${e.message}")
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
    fun loadFrom(file: File): SkillMeta? {
        val parsed = rt().parseMeta(file)
        if (parsed == null || !parsed.optBoolean("ok", false)) {
            ToolLogger.log(
                "Skill",
                "跳过 ${file.name}：${parsed?.optString("error") ?: "解析失败"}"
            )
            return null
        }
        val meta = parsed.optJSONObject("meta") ?: JSONObject()
        val name = file.nameWithoutExtension
        val description = meta.optString("DESCRIPTION", "").trim()
        val timeout = meta.optInt("TIMEOUT", 60).coerceIn(1, 3600)

        val params = mutableMapOf<String, SkillParam>()
        meta.optJSONObject("PARAMS")?.let { pObj ->
            pObj.keys().forEach { k ->
                val p = pObj.optJSONObject(k) ?: return@forEach
                val type = p.optString("type", "string")
                    .takeIf { it in listOf("string", "integer", "number", "boolean") }
                    ?: "string"
                params[k] = SkillParam(
                    type = type,
                    description = p.optString("description", ""),
                    required = p.optBoolean("required", false)
                )
            }
        }

        val configSpec = mutableMapOf<String, SkillConfigParam>()
        meta.optJSONObject("CONFIG")?.let { cObj ->
            cObj.keys().forEach { k ->
                val c = cObj.optJSONObject(k) ?: return@forEach
                val type = c.optString("type", "string")
                    .takeIf { it in listOf("string", "integer", "number", "boolean") }
                    ?: "string"
                configSpec[k] = SkillConfigParam(
                    type = type,
                    description = c.optString("description", ""),
                    secret = c.optBoolean("secret", false),
                    default = if (c.has("default")) c.opt("default") else null
                )
            }
        }

        return SkillMeta(
            name = name,
            description = description,
            timeout = timeout,
            params = params,
            configSpec = configSpec,
            file = file
        )
    }

    // 脚本配置（scripts/<name>.config.json）

    /** 某个脚本的配置文件。 */
    fun configFile(name: String): File = File(scriptsDir(), "$name.config.json")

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
                    values[k] = if (raw is String) SecretCodec.deobfuscate(raw) else raw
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
            ToolLogger.log("Skill", "读取配置失败 ${f.name}：${e.javaClass.simpleName}: ${e.message}")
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
            val msg = "保存配置失败：${e.javaClass.simpleName}: ${e.message}"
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
            o.put(k, if (v is String) SecretCodec.deobfuscate(v) else v)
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

        val root = scriptsDir()
        val file = File(root, "$n$EXT")
        if (file.exists()) return "脚本已存在：$n（如需修改请先删除，或换个名字）"

        val header = buildString {
            append("# -*- coding: utf-8 -*-\n")
            append("# FurAgent 自定义脚本。元数据由工具自动生成，可手动修改。\n")
            append("NAME = ").append(pyStr(n)).append("\n")
            append("DESCRIPTION = ").append(pyStr(description)).append("\n")
            append("PARAMS = ").append(pyLiteral(params ?: JSONObject())).append("\n")
            if (config != null && config.length() > 0) {
                append("CONFIG = ").append(pyLiteral(config)).append("\n")
            }
            append("TIMEOUT = ").append(timeout.coerceIn(1, 3600)).append("\n")
            append("\n")
        }

        return try {
            file.writeText(header + code.trimStart('\n', '\r') + "\n", Charsets.UTF_8)
            ToolLogger.log("Skill", "已创建脚本 $n：${file.absolutePath}")
            null
        } catch (e: Exception) {
            val msg = "创建脚本失败：${e.javaClass.simpleName}: ${e.message}"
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
        val meta = find(name) ?: return "脚本不存在：$name"
        val err = deleteFile(meta.file, name)
        if (err == null) deleteConfig(name)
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
            if (!t.delete()) {
                val msg = "删除失败（可能被占用或无权限）：${t.absolutePath}"
                ToolLogger.log("Skill", msg)
                msg
            } else {
                ToolLogger.log("Skill", "已删除脚本 $label：${t.absolutePath}")
                null
            }
        } catch (e: Exception) {
            val msg = "删除 $label 失败：${e.javaClass.simpleName}: ${e.message}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /**
     * 手动创建一个示例脚本（用户主动触发，便于学习脚本格式）。
     *
     * 示例脚本同时是「编写规范说明书」：头部注释分八节讲清楚文件位置、元数据、
     * PARAMS/CONFIG 格式、运行时怎么拿参数和配置、怎么返回结果、必须遵守的约定、调试方法。
     */
    fun createExample(): String? {
        val root = scriptsDir()
        val file = File(root, "example_hello$EXT")
        if (file.exists()) return "示例脚本已存在：${file.absolutePath}"
        return try {
            file.writeText(EXAMPLE_SCRIPT, Charsets.UTF_8)
            ToolLogger.log("Skill", "已创建示例脚本：${file.absolutePath}")
            null
        } catch (e: Exception) {
            val msg = "创建示例脚本失败：${e.javaClass.simpleName}: ${e.message}"
            ToolLogger.log("Skill", msg)
            msg
        }
    }

    /** 确保脚本目录存在，并在为空时写入示例脚本。 */
    fun ensureExample() {
        try {
            val root = scriptsDir()
            val existing = root.listFiles { f -> f.isFile && f.name.endsWith(EXT, ignoreCase = true) }
            if (!existing.isNullOrEmpty()) return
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

    /** 示例脚本全文（= 编写规范说明书）。 */
    private val EXAMPLE_SCRIPT = """
# -*- coding: utf-8 -*-
# ============================================================================
# FurAgent 自定义脚本 —— 完整示例 / 编写规范
#
# 这个文件同时是「能跑的脚本」和「怎么写脚本的说明书」。
# 写新脚本前先读一遍，照着改就行。
# ============================================================================
#
# 【一、文件放哪】
#   ~/.furagent/scripts/<脚本名>.py
#   一个 .py 一个脚本，文件名（去掉 .py）就是脚本名，也是工具名后缀。
#   脚本名只能用字母、数字、下划线、连字符。
#   例：example_hello.py → 工具名 pytool_example_hello
#
# 【二、头部元数据（模块级变量，必须写在文件最外层）】
#   NAME        脚本名（一般与文件名一致）
#   DESCRIPTION 给 AI 看的说明：这个脚本干什么、什么时候该用、有什么坑
#   PARAMS      调用参数定义（AI 调用时传的，每次都可能不同）
#   CONFIG      配置项定义（长期保存的值，如 API Key、默认路径）
#   TIMEOUT     超时秒数（1-3600，默认 60）
#
#   注意：这些变量必须用「字面量」写（字符串/数字/字典/列表），
#   不能用变量拼接或函数调用，否则解析器读不到。
#
# 【三、PARAMS 格式】
#   PARAMS = {
#       "参数名": {
#           "type": "string",        # string / integer / number / boolean
#           "description": "说明",    # 给 AI 看，写清楚格式和例子
#           "required": True,        # 必填
#       },
#   }
#
# 【四、CONFIG 格式（可选）—— 脚本向 FurAgent 请求配置】
#   CONFIG = {
#       "配置名": {
#           "type": "string",        # string / integer / number / boolean
#           "description": "说明",    # 敏感项必须写清楚去哪申请、什么格式
#           "secret": True,          # 敏感值：落盘加密、UI 打码、AI 读不到明文
#           "default": "默认值",      # 可选，没填时用这个
#       },
#   }
#
#   这是脚本「请求配置」的唯一方式：在头部 CONFIG 里声明你要什么，
#   FurAgent 在导入脚本时就会注册这些配置项，用户可以在
#   「自定义脚本 → 配置」里填，运行时自动注入给你。
#   没在 CONFIG 里声明的项，运行时拿不到。
#
#   【敏感项（secret: True）的规则】
#     - 落盘加密：存在 <脚本名>.config.json 里的是 sk-<base64> 混淆串，
#       不是明文。AI 用 read_file 读配置文件也只能看到混淆串。
#     - 运行时明文：FurAgent 注入 _config 前已解密，脚本拿到的就是明文；
#       不要在脚本里自己解 sk- 前缀，更不要把值再写回配置文件。
#     - UI 打码：配置弹窗里默认显示 gith****Qzxp，点小眼睛才看完整值。
#     - AI 不写不读：密钥由用户手动填。AI 不能用 pytool(op=config) 写密钥，
#       也不该去 read_file 读配置文件。
#     - 必须写 description：说明去哪申请、什么格式，否则创建脚本会被拒绝。
#
# 【五、运行时怎么拿到参数和配置】
#   FurAgent 启动脚本时：
#     - 往 stdin 写一行 JSON（参数 + 配置）
#     - 参数在顶层，配置在 "_config" 字段里
#     - 同时设置环境变量 FURAGENT_SKILL_CONFIG（配置的 JSON 字符串）
#
#   args = json.loads(sys.stdin.readline() or "{}")
#   who  = args.get("who", "世界")          # 普通参数
#   cfg  = args.get("_config", {})          # 配置项（推荐）
#   key  = cfg.get("api_key", "")
#
#   两种取配置的方式等价，任选一种：
#     cfg = args.get("_config") or {}                      # 从 stdin
#     cfg = json.loads(os.environ.get("FURAGENT_SKILL_CONFIG") or "{}")  # 从环境变量
#
# 【六、怎么返回结果】
#   往 stdout 打一行 JSON（最后一行会被解析）：
#     成功：{"ok": true, "result": "给 AI 看的文本"}
#     失败：{"ok": false, "error": "错误原因"}
#
#   result 可以是字符串，也可以是对象/数组（会被转成 JSON 文本）。
#   一定要用 ensure_ascii=False，否则中文会变成 \uXXXX。
#
# 【七、必须遵守的约定】
#   1. 不要用 input() 交互 —— 没有人在键盘前，会卡死到超时。
#   2. 不要往 stdout 打调试信息 —— 会污染 JSON 解析。
#      要调试就打到 stderr（sys.stderr.write），FurAgent 会收进日志。
#   3. 所有异常都要捕获，返回 {"ok": false, "error": ...}，
#      否则 AI 只能看到「退出码 1」这种没用的信息。
#   4. 长任务要自己控制时间，别超过 TIMEOUT。
#   5. 路径参数直接用用户给的字符串即可，FurAgent 不限制路径。
#   6. 需要第三方库时，优先用标准库；非标准库要在 DESCRIPTION 里写明依赖。
#   7. 敏感配置（API Key 等）一律声明 secret: True，不要写进 PARAMS，
#      也不要硬编码在代码里。
#   8. 【通用性铁律】凡是「换个人/换个场景就可能不同」的值，一律走 PARAMS 或 CONFIG，
#      禁止写死在代码里。详见第九节。这是脚本能否复用的关键。
#
# 【八、通用性：禁止硬编码（最重要）】
#   AI 写脚本最常见的毛病：把本该由调用方给的值写死进代码，导致脚本只能跑一次。
#   写每个字面量前先问自己：「换个人用、换个文件/站点/阈值，这个值会不会变？」
#   会变就必须参数化 —— 普通参数进 PARAMS，长期设置进 CONFIG，敏感值进 CONFIG(secret)。
#
#   必须参数化的典型值（禁止出现在函数体里）：
#     - 路径/文件名/目录：不要写 "C:\\data\\report.xlsx"，用 PARAMS 传路径
#     - 名字/关键词/ID：不要写死 "小明"、"issue 123"，用 PARAMS
#     - URL / API 地址 / 模型名：用 CONFIG（换环境只改配置不改代码）
#     - 阈值/次数/超时/间隔：用 CONFIG 给默认值，允许覆盖
#     - 模板文案/标题/格式串：用 CONFIG 或 PARAMS，别揉进字符串常量
#     - 分隔符/编码/日期格式：能配就配，至少集中成模块级常量并注释
#
#   正例（通用）：
#     PARAMS = {"src": {"type":"string","description":"源文件路径","required":True}}
#     CONFIG = {"model": {"type":"string","description":"模型名","default":"gpt-4o"}}
#     def main():
#         src = args["src"]; model = cfg["model"]   # 全部来自外部
#
#   反例（硬编码，禁止）：
#     def main():
#         src = "C:\\Users\\someone\\data.xlsx"   # ✗ 写死路径
#         r = requests.get("https://api.xxx.com/v1")  # ✗ 写死 URL
#         for i in range(5): ...                        # ✗ 写死次数
#
#   唯一允许写死的：协议常量、数学常数、固定的输出字段名（如 "ok"/"result"）、
#   以及示例/默认值本身（放在 PARAMS/CONFIG 的 default 里）。
#
# 【九、调试方法】
#   在「自定义脚本」页点「试运行」，填参数直接跑，看返回。
#   或者命令行：
#     echo {"who":"世界"} | python example_hello.py
# ============================================================================

NAME = "example_hello"
DESCRIPTION = (
    "示例脚本 / 编写规范。向指定对象打招呼，演示参数传递、配置读取、"
    "敏感配置（secret）声明、错误处理和结果返回的完整写法。"
    "写新脚本时可以直接复制这个文件改。"
    "【通用性铁律】凡是会变的值（路径/名字/URL/阈值/模板）必须走 PARAMS 或 CONFIG，"
    "禁止硬编码在代码里，否则脚本只能跑一次、不通用。"
)
PARAMS = {
    "who": {
        "type": "string",
        "description": "打招呼的对象，例如「世界」「小明」",
        "required": True,
    },
    "times": {
        "type": "integer",
        "description": "重复几次，默认 1，最大 10",
        "required": False,
    },
    "shout": {
        "type": "boolean",
        "description": "是否用感叹号加强语气，默认 false",
        "required": False,
    },
}
CONFIG = {
    "greeting": {
        "type": "string",
        "description": "问候语前缀，默认「你好」",
        "default": "你好",
    },
    "signature": {
        "type": "string",
        "description": "结尾署名，留空则不加",
        "default": "",
    },
    "repeat_limit": {
        "type": "integer",
        "description": "times 参数的上限，默认 10",
        "default": 10,
    },
    # ↓ 敏感项示例：落盘加密、UI 打码、AI 读不到明文。
    #   真实脚本里这里换成 API Key / Token 之类。
    #   description 必须写清楚去哪申请、什么格式，否则创建脚本会被拒绝。
    "api_token": {
        "type": "string",
        "description": "示例敏感项（演示 secret 用法）。真实场景填 API Key，"
                       "例如 GitHub PAT（github_pat_ 开头）。留空则跳过鉴权演示。",
        "secret": True,
        "default": "",
    },
}
TIMEOUT = 30

import json
import os
import sys


def out(obj):
    # 统一的输出函数：一行 JSON 到 stdout。
    print(json.dumps(obj, ensure_ascii=False))


def load_config(args):
    # 取配置。优先用 stdin 注入的 _config，回退到环境变量。
    #
    # 两种方式 FurAgent 都会提供，任选一种即可。
    # 这里演示回退写法，方便脚本单独在命令行调试。
    cfg = args.get("_config")
    if isinstance(cfg, dict) and cfg:
        return cfg
    raw = os.environ.get("FURAGENT_SKILL_CONFIG") or ""
    if raw.strip():
        try:
            return json.loads(raw)
        except Exception:
            pass
    return {}


def main():
    # ---- 1. 读参数 ----
    raw = sys.stdin.readline()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception as e:
        out({"ok": False, "error": "参数解析失败：%s" % e})
        return

    # ---- 2. 读配置（FurAgent 注入的 _config / 环境变量）----
    cfg = load_config(args)

    # ---- 3. 取参数并做校验 ----
    who = (args.get("who") or "").strip()
    if not who:
        out({"ok": False, "error": "缺少必填参数 who"})
        return

    # 配置项可能是字符串（用户手填）也可能是数字，统一转 int
    try:
        limit = int(cfg.get("repeat_limit") or 10)
    except (TypeError, ValueError):
        limit = 10
    limit = max(1, min(100, limit))

    try:
        times = int(args.get("times") or 1)
    except (TypeError, ValueError):
        out({"ok": False, "error": "times 必须是整数"})
        return
    times = max(1, min(limit, times))

    shout = bool(args.get("shout"))

    greeting = (cfg.get("greeting") or "你好").strip()
    signature = (cfg.get("signature") or "").strip()

    # 敏感项：这里只演示「拿到了」，实际脚本里拿去调 API。
    # 注意：不要把 token 打进 result 返回给 AI，只报告是否配置。
    token = (cfg.get("api_token") or "").strip()

    # ---- 4. 干活 ----
    lines = []
    for _ in range(times):
        line = "%s，%s" % (greeting, who)
        if shout:
            line += "！！！"
        else:
            line += "！"
        lines.append(line)

    if signature:
        lines.append("")
        lines.append("—— %s" % signature)

    # 只报告敏感项是否配置，不回显值
    lines.append("")
    lines.append("[api_token] %s" % ("已配置（长度 %d）" % len(token) if token else "未配置"))

    # ---- 5. 返回结果 ----
    out({"ok": True, "result": "\n".join(lines)})


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        # 兜底：任何未捕获异常都转成结构化错误，别让 AI 只看到退出码
        out({"ok": False, "error": "%s: %s" % (type(e).__name__, e)})
""".trimStart('\n')
}
