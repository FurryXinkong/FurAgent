package net.xinkong.furagent.desktop.system.native

import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.DesktopPlatform
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * scrcpy 可执行文件定位器。
 *
 * scrcpy 是 Genymobile 的开源项目（Apache License 2.0），官方 Windows zip 开箱即用。
 * 我们不随 FurAgent 分发二进制，只提供定位与调用：
 *  1. 用户在 config/scrcpy.json 里显式指定的路径
 *  2. PATH 中的 scrcpy
 *  3. 内置资源目录 resources/<platform>/scrcpy/（用户自行放入官方 zip 解压内容）
 *
 * 合规：二进制由用户自行获取并放置；本项目只引用不修改，不做商标宣传。
 * 详见 resources/<platform>/scrcpy/LICENSE 与 NOTICE。
 */
object ScrcpyLocator {
    private const val TAG = "Scrcpy"

    data class Located(
        val exe: File,
        val version: String,
        val source: String
    )

    @Volatile private var cached: Located? = null
    @Volatile private var missExpireAt: Long = 0L
    private const val MISS_TTL_MS = 5_000L

    fun clearCache() {
        cached = null
        missExpireAt = 0L
    }

    fun locate(): Located? {
        cached?.let { return it }
        if (System.currentTimeMillis() < missExpireAt) return null
        val found = probe()
        if (found != null) cached = found
        else missExpireAt = System.currentTimeMillis() + MISS_TTL_MS
        return found
    }

    private fun probe(): Located? {
        val candidates = linkedMapOf<String, File>()

        // 1. 用户显式配置
        configuredPath()?.let { candidates["config"] = it }
        // 2. PATH
        findOnPath()?.let { candidates["PATH"] = it }
        // 3. 内置资源目录。每个候选独立 key——共用一个 key 会只留最后一个（开发期路径），
        //    打包版唯一有效的 $APPDIR/resources/scrcpy 被覆盖丢失，导致报 scrcpy not found。
        bundledCandidates().forEachIndexed { i, exe -> candidates["bundled#$i"] = exe }

        for ((source, exe) in candidates) {
            if (!exe.isFile) continue
            val version = versionOf(exe) ?: continue
            DesktopLogger.info(TAG, "定位到 scrcpy=$version 路径=${exe.absolutePath} 来源=$source")
            return Located(exe, version, source)
        }
        return null
    }

    private fun configuredPath(): File? {
        return try {
            val cfg = File(net.xinkong.furagent.desktop.data.DesktopPaths.configDir(), "scrcpy.json")
            if (!cfg.isFile) return null
            val json = org.json.JSONObject(cfg.readText(Charsets.UTF_8))
            val raw = json.optString("path", "").trim()
            if (raw.isBlank()) return null
            expandHome(File(raw))
        } catch (e: Exception) {
            DesktopLogger.warn(TAG, "读取 scrcpy.json 失败：${e.message}")
            null
        }
    }

    private fun findOnPath(): File? {
        val name = if (DesktopPlatform.isWindows) "scrcpy.exe" else "scrcpy"
        val path = System.getenv("PATH") ?: return null
        return path.split(File.pathSeparator)
            .mapNotNull { dir -> runCatching { File(dir, name).takeIf { it.isFile } }.getOrNull() }
            .firstOrNull()
    }

    private fun bundledCandidates(): List<File> {
        val sub = "scrcpy"
        val exeName = if (DesktopPlatform.isWindows) "scrcpy.exe" else "scrcpy"
        return listOfNotNull(
            System.getProperty("compose.application.resources.dir")?.let { File(it, "$sub/$exeName") },
            File("resources/windows-x64/$sub/$exeName"),
            File(System.getProperty("user.dir"), "desktopApp/resources/windows-x64/$sub/$exeName"),
        )
    }

    private fun expandHome(f: File): File {
        val p = f.path
        if (p == "~" || p.startsWith("~/") || p.startsWith("~\\")) {
            return File(System.getProperty("user.home"), p.substring(2))
        }
        return f
    }

    /** 用 --version 校验可执行文件真的可用，并返回版本串。 */
    private fun versionOf(exe: File): String? = try {
        val p = ProcessBuilder(exe.absolutePath, "--version")
            .directory(exe.parentFile) // 同目录 dll / scrcpy-server 依赖工作目录
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && out.isNotBlank()) {
            out.lineSequence().firstOrNull()?.trim()?.take(120)
        } else null
    } catch (_: Exception) { null }

    /** adb 位置：优先从 scrcpy 同目录找，其次 PATH。 */
    fun adb(located: Located): File? {
        val name = if (DesktopPlatform.isWindows) "adb.exe" else "adb"
        val sibling = File(located.exe.parentFile, name)
        if (sibling.isFile) return sibling
        val path = System.getenv("PATH") ?: return null
        return path.split(File.pathSeparator)
            .mapNotNull { dir -> runCatching { File(dir, name).takeIf { it.isFile } }.getOrNull() }
            .firstOrNull()
    }
}
