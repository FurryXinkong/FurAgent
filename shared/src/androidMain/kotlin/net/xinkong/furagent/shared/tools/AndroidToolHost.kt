package net.xinkong.furagent.shared.tools

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class AndroidToolHost(
    private val context: Context
) : JvmFileToolHost() {

    private val sdcardPath: String by lazy {
        try {
            Environment.getExternalStorageDirectory().absolutePath
        } catch (e: Exception) {
            ToolLogger.log(
                "ToolHost",
                "获取外部存储路径失败，回退到 /sdcard：${e.describe}"
            )
            "/sdcard"
        }
    }

    private val envPrefs by lazy {
        context.getSharedPreferences("FurAgentEnv", Context.MODE_PRIVATE)
    }

    override fun resolvePath(input: String): String? {
        val t = input.trim().trim('"', '\'', '`')
        if (t.isBlank()) return null

        val expanded = expandAlias(t)

        return PathResolver.check(expanded).resolved
    }

    private fun expandAlias(path: String): String =
        net.xinkong.furagent.shared.util.PathAlias.expandAndroid(path, sdcardPath)

    override fun log(tag: String, message: String) {
        try { android.util.Log.d(tag, message) } catch (_: Exception) { }
        try { ToolLogger.log(tag, message) } catch (_: Exception) { }
    }

    override val trashRoot: File by lazy {
        File(context.filesDir, "temp/trash")
    }

    // KV 存储（env_ 前缀）

    override suspend fun kvGet(key: String): String? = withContext(Dispatchers.IO) {
        envPrefs.getString(ToolPrefixes.ENV + key, null)
    }

    override suspend fun kvSet(key: String, value: String) = withContext(Dispatchers.IO) {
        envPrefs.edit().putString(ToolPrefixes.ENV + key, value).apply()
    }

    override suspend fun kvRemove(key: String) = withContext(Dispatchers.IO) {
        envPrefs.edit().remove(ToolPrefixes.ENV + key).apply()
    }

    override suspend fun kvListAll(): Map<String, String> = withContext(Dispatchers.IO) {
        envPrefs.all
            .filterKeys { ToolPrefixes.isEnv(it) }
            .mapKeys { it.key.removePrefix(ToolPrefixes.ENV) }
            .mapValues { it.value.toString() }
    }

    override suspend fun kvClear() = withContext(Dispatchers.IO) {
        val e = envPrefs.edit()
        envPrefs.all.keys.filter { ToolPrefixes.isEnv(it) }.forEach { e.remove(it) }
        e.apply()
    }
}