package net.xinkong.furagent.shared.superagent

import org.json.JSONObject
import java.io.File

/**
 * API 注册表：内置 API 自动可用，scripts/apis/<name>/main.py 自动注册为 <NAME>。
 * config/superagent/apis 下的 .api.json 只是可选覆盖（改名、超时、禁用），不是必填注册表。
 */
class ApiRegistry(
    private val configDir: File,
    private val scriptsDir: File,
    private val context: BuiltinApiContext,
    private val python: PythonApiExecutor? = null
) {
    @Volatile
    private var apis = emptyMap<String, ApiDescriptor>()
    @Volatile
    private var signature = ""

    fun list(): List<ApiDescriptor> = apis.values.sortedBy { it.name }

    fun find(name: String): ApiDescriptor? = apis[name]

    /** 返回 true 表示这一轮配置发生了变化。 */
    @Synchronized
    fun reloadIfChanged(now: Long = System.currentTimeMillis()): Boolean {
        val configFiles = (File(configDir, "apis").listFiles { f ->
            f.isFile && f.name.endsWith(".api.json")
        } ?: emptyArray()).sortedBy { it.name }
        val scriptDirs = (scriptsDir.listFiles { it.isDirectory } ?: emptyArray()).sortedBy { it.name }
        val scriptFiles = scriptDirs.mapNotNull { File(it, "main.py").takeIf { f -> f.isFile } }
        val master = File(scriptsDir, "config.json")
        val nextSignature = (configFiles.map { "c:${it.name}:${it.lastModified()}:${it.length()}" } +
            scriptFiles.map { "s:${it.parentFile.name}:${it.lastModified()}:${it.length()}" } +
            listOf("m:${master.lastModified()}:${master.length()}"))
            .joinToString("|")
        if (nextSignature == signature) return false

        val loaded = linkedMapOf<String, ApiDescriptor>()
        BuiltinApis.names().sorted().forEach { name ->
            loaded[name] = ApiDescriptor(name = name, kind = ApiDescriptor.KIND_BUILTIN, impl = name)
        }
        configFiles.forEach { f ->
            val api = ApiDescriptor.load(f) ?: return@forEach
            if (api.kind == ApiDescriptor.KIND_BUILTIN && api.name !in BuiltinApis.names()) return@forEach
            loaded[api.name] = api
        }
        val overrides = try {
            if (master.isFile) JSONObject(master.readText(Charsets.UTF_8)).optJSONObject("apis") else null
        } catch (_: Exception) { null }
        overrides?.keys()?.forEach { name ->
            val obj = overrides.optJSONObject(name) ?: return@forEach
            val api = ApiDescriptor.fromJson(JSONObject(obj.toString()).apply {
                if (!has("name")) put("name", name)
            }) ?: return@forEach
            loaded[api.name] = api
        }
        scriptFiles.forEach { f ->
            val name = apiNameOf(f.parentFile.name)
            if (name.isBlank() || loaded.containsKey(name)) return@forEach
            loaded[name] = ApiDescriptor(
                name = name,
                kind = ApiDescriptor.KIND_PYTHON,
                impl = "${f.parentFile.name}/main.py",
                title = f.parentFile.name,
                timeoutSec = timeoutOf(f)
            )
        }
        apis = loaded
        signature = nextSignature
        return true
    }

    /** scripts/apis/check_deploy -> CHECK_DEPLOY；非法目录名跳过。 */
    private fun apiNameOf(dir: String): String {
        val raw = dir.trim().uppercase().map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")
        if (raw.isBlank() || !raw.first().isLetter()) return ""
        return raw
    }

    /** 脚本头部可以写 TIMEOUT = 20 覆盖默认 30 秒。 */
    private fun timeoutOf(file: File): Int {
        val head = try {
            file.readText(Charsets.UTF_8).lineSequence().take(40).joinToString("\n")
        } catch (_: Exception) { return 30 }
        return Regex("""(?m)^TIMEOUT\s*=\s*(\d+)""")
            .find(head)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 300) ?: 30
    }

    fun invoke(name: String, args: JSONObject): ApiResult {
        val api = apis[name] ?: return ApiResult.error("API not registered: $name")
        if (!api.enabled) return ApiResult.error("API disabled: $name")
        return when (api.kind) {
            ApiDescriptor.KIND_BUILTIN -> BuiltinApis.invoke(name, args, context)
            ApiDescriptor.KIND_PYTHON -> {
                val executor = python ?: return ApiResult.error("Python API executor unavailable")
                val script = File(scriptsDir, api.impl)
                if (!script.isFile || script.canonicalPath.startsWith(scriptsDir.canonicalPath).not()) {
                    ApiResult.error("python script not found or outside scripts dir: ${api.impl}")
                } else executor.execute(script, args.toString(), api.timeoutSec)
            }
            else -> ApiResult.error("unsupported API kind: ${api.kind}")
        }
    }
}
