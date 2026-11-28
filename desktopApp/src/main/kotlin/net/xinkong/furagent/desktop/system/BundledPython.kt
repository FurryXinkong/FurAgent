package net.xinkong.furagent.desktop.system

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 随 FurAgent 安装包分发的 Python 运行时定位。
 *
 * 打包方式（Compose Desktop appResourcesRootDir）：
 *   desktopApp/resources/windows-x64/python/  → 安装包内的 python/ 目录
 * 运行时通过 `compose.application.resources.dir` 系统属性找到该目录。
 * `gradle run` 开发期该属性为空，回退到项目根的 resources/windows-x64/。
 *
 * 选择完整 CPython（非 embeddable），自带 pip；site-packages 指向用户目录
 * ~/.furagent/python-packages，保证 pip install 的包能持久且被脚本看到。
 *
 * 协议：CPython 为 PSF License v2（宽松，允许闭源再分发）。
 * 随包分发时必须保留 LICENSE.txt / ACKNOWLEDGEMENTS（构建任务负责放入 python/ 目录）。
 */
object BundledPython {

    /** 内置运行时的根目录（含 python.exe）。未找到返回 null。 */
    fun runtimeDir(): File? {
        val candidates = listOfNotNull(
            System.getProperty("compose.application.resources.dir")?.let { File(it, "python") },
            File("resources/windows-x64/python"), // gradle run 开发期
            File(System.getProperty("user.dir"), "desktopApp/resources/windows-x64/python"),
        )
        return candidates.firstOrNull { dir ->
            val exe = File(dir, if (isWindows()) "python.exe" else "bin/python3")
            exe.isFile && exe.canExecute()
        }
    }

    /** 内置解释器路径；未打包返回 null。 */
    fun executable(): String? = runtimeDir()?.let { dir ->
        File(dir, if (isWindows()) "python.exe" else "bin/python3").absolutePath
    }

    /** 校验可用（能跑 --version），带超时。 */
    fun isUsable(): Boolean {
        val exe = executable() ?: return false
        return try {
            val p = ProcessBuilder(exe, "--version").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && out.startsWith("Python 3")
        } catch (_: Exception) { false }
    }

    /**
     * 给子进程注入环境变量，让内置 Python 的 pip 把包装到用户目录：
     *  - PYTHONUSERBASE 指向 ~/.furagent/python-packages
     *  - PYTHONPATH 追加该目录下的 site-packages
     * 返回需要设置的变量；调用方合并进 ProcessBuilder.environment()。
     */
    fun environment(): Map<String, String> {
        val dir = runtimeDir() ?: return emptyMap()
        val userBase = File(System.getProperty("user.home"), ".furagent/python-packages").apply { mkdirs() }
        val ver = pythonVersionTag(dir) ?: return mapOf("PYTHONUSERBASE" to userBase.absolutePath)
        val siteDir = File(userBase, "lib/python$ver/site-packages")
        return mapOf(
            "PYTHONUSERBASE" to userBase.absolutePath,
            "PYTHONPATH" to siteDir.absolutePath,
        )
    }

    /** 从 `python --version` 输出拿 "Python 3.12.1" → "3.12"。 */
    private fun pythonVersionTag(dir: File): String? {
        val exe = File(dir, if (isWindows()) "python.exe" else "bin/python3")
        return try {
            val p = ProcessBuilder(exe.absolutePath, "--version").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (p.waitFor(5, TimeUnit.SECONDS)) {
                Regex("Python (\\d+\\.\\d+)").find(out)?.groupValues?.get(1)
            } else null
        } catch (_: Exception) { null }
    }

    private fun isWindows(): Boolean =
        DesktopPlatform.isWindows
}
