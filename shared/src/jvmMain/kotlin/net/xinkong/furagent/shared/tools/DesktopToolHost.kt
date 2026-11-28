package net.xinkong.furagent.shared.tools

import net.xinkong.furagent.shared.util.describe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Paths

/**
 * 桌面端 ToolHost。
 *
 * 不做任何路径白名单/黑名单检查。
 * resolvePath 只负责别名展开（~ / 桌面 / 下载 / 文档 / 图片 / 音乐）与绝对化。
 */
class DesktopToolHost : JvmFileToolHost() {

    private val envFile: File by lazy {
        val dir = File(System.getProperty("user.home") ?: ".", ".furagent/config")
        if (!dir.exists()) dir.mkdirs()
        File(dir, "env.json")
    }

    // env.json 读写的串行保护。
    // 原来读和写都无锁，两个协程同时 kvSet 会互踩同一个 .tmp 文件。
    private val envFileLock = Any()

    override fun resolvePath(input: String): String? {
        return try {
            val t = input.trim().trim('"', '\'', '`')
            if (t.isBlank()) return null

            val home = System.getProperty("user.home") ?: return null
            val expanded = if (t.startsWith("~")) home + t.substring(1) else t

            val aliased = expandAlias(expanded, home)

            try {
                Paths.get(aliased).toAbsolutePath().normalize().toString()
            } catch (e: Exception) {
                ToolLogger.log(
                    "ToolHost",
                    "路径绝对化失败，回退原值：$aliased - ${e.describe}"
                )
                aliased
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "路径解析异常：$input - ${e.describe}"
            )
            null
        }
    }

    private fun expandAlias(path: String, home: String): String =
        net.xinkong.furagent.shared.util.PathAlias.expandDesktop(path, home)

    override val trashRoot: File by lazy {
        val home = System.getProperty("user.home") ?: "."
        File(home, ".furagent/temp/trash")
    }

    // KV 存储（全部经 envFileLock 串行化）

    override suspend fun kvGet(key: String): String? = withContext(Dispatchers.IO) {
        try {
            synchronized(envFileLock) { readEnvFileLocked()[key] }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "读取变量失败：$key - ${e.describe}"
            )
            null
        }
    }

    override suspend fun kvSet(key: String, value: String) = withContext(Dispatchers.IO) {
        try {
            synchronized(envFileLock) {
                val map = readEnvFileLocked().toMutableMap()
                map[key] = value
                writeEnvFileLocked(map)
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "写入变量失败：$key - ${e.describe}"
            )
        }
    }

    override suspend fun kvRemove(key: String) = withContext(Dispatchers.IO) {
        try {
            synchronized(envFileLock) {
                val map = readEnvFileLocked().toMutableMap()
                map.remove(key)
                writeEnvFileLocked(map)
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "删除变量失败：$key - ${e.describe}"
            )
        }
    }

    override suspend fun kvListAll(): Map<String, String> = withContext(Dispatchers.IO) {
        try {
            synchronized(envFileLock) { readEnvFileLocked() }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "列出变量失败 - ${e.describe}"
            )
            emptyMap()
        }
    }

    override suspend fun kvClear() = withContext(Dispatchers.IO) {
        try {
            synchronized(envFileLock) { writeEnvFileLocked(emptyMap()) }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "清空变量失败 - ${e.describe}"
            )
        }
    }

    /** 无锁版本：必须在持有 envFileLock 时调用。 */
    private fun readEnvFileLocked(): Map<String, String> {
        if (!envFile.exists()) return emptyMap()
        return try {
            val o = JSONObject(envFile.readText(Charsets.UTF_8))
            val map = mutableMapOf<String, String>()
            o.keys().forEach { k -> map[k] = o.optString(k, "") }
            map
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "env.json 解析失败：${envFile.absolutePath} - ${e.describe}"
            )
            emptyMap()
        }
    }

    /** 无锁版本：必须在持有 envFileLock 时调用。 */
    private fun writeEnvFileLocked(map: Map<String, String>) {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        val tmp = File(envFile.parentFile, envFile.name + ".tmp")
        try {
            tmp.writeText(o.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(envFile)) {
                envFile.writeText(o.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "写入 env.json 失败：${envFile.absolutePath} - ${e.describe}"
            )
            try { tmp.delete() } catch (_: Exception) { }
        }
    }
}