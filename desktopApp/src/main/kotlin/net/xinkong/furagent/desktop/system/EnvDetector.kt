package net.xinkong.furagent.desktop.system

import kotlinx.coroutines.*
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 通用环境检测。
 *
 * 检测本机装了哪些开发工具（可多版本），用于：
 *  - 功能页「环境」tab 展示已检测到的工具与路径
 *  - 未安装时给出一键安装命令（winget / brew / apt）
 *  - AI 通过 env 工具查询路径/版本、触发安装
 *  - Agent 系统提示词注入"已安装工具"清单
 *
 * 设计约定：
 *  - 只显示检测到的工具（detected=true）；未检测到的不进列表，但 AI 仍能查询安装命令。
 *  - 每个工具可有多个安装（如多个 JDK），[ToolStatus.installations] 列出全部，[path] 指向首选。
 *  - 探测只查 PATH + 平台常见目录，不执行特权操作；超时 4s。
 */
object EnvDetector {

    data class Installation(
        val path: String,
        val version: String,
        val source: String, // "PATH" / 目录名 / "custom"
    )

    data class ToolDef(
        val key: String,
        val displayName: String,
        val description: String,
        val probeCommand: List<String>,
        /** Windows 下的可执行文件名（用于全盘 PATH 扫描找多版本）。 */
        val exeNames: List<String> = listOf(probeCommand.first()),
        /** PATH 之外的常见安装目录（支持 %VAR% 占位），用于找多版本。 */
        val extraDirs: List<String> = emptyList(),
        val windowsInstall: String,
        val macInstall: String,
        val linuxInstall: String,
    )

    data class ToolStatus(
        val key: String,
        val displayName: String,
        val description: String,
        val detected: Boolean,
        val version: String,
        val path: String,
        val installCommand: String,
        val installations: List<Installation> = emptyList(),
        /** 伴随工具版本（已并入本卡，不再单列）：如 "pip 26.3" / "javac 21.0.1" / "npm 10.2"。 */
        val companions: String = "",
    ) {
        /** 供 UI/AI 展示：版本 + 路径，多版本时逐个列出。 */
        fun describe(): String = buildString {
            append(displayName)
            if (version.isNotBlank()) append(" $version")
            append(" @ ").append(path.ifBlank { "(未知路径)" })
            if (companions.isNotBlank()) append(" · ").append(companions)
            if (installations.size > 1) {
                append(" [共 ${installations.size} 个版本]")
            }
        }
    }

    /**
     * 工具清单。覆盖主流开发/运行环境；AI 需要的都列进来。
     * 只保留 FurAgent 场景真会用、且有可靠安装命令的。
     */
    val TOOLS: List<ToolDef> = listOf(
        ToolDef("java", "Java (JDK)", "运行 .jar、编译 Java/Kotlin", listOf("java", "-version"),
            exeNames = listOf("java.exe"),
            extraDirs = listOf(
                "%ProgramFiles%\\Java", "%ProgramFiles(x86)%\\Java", "%LOCALAPPDATA%\\Programs\\Eclipse Adoptium",
                "C:\\Program Files\\Android\\Android Studio\\jbr", "%USERPROFILE%\\.jdks"
            ),
            windowsInstall = "winget install Microsoft.OpenJDK.21", macInstall = "brew install openjdk@21", linuxInstall = "sudo apt install openjdk-21-jdk"),
        ToolDef("node", "Node.js", "运行 JS/TS 脚本、npm", listOf("node", "--version"),
            exeNames = listOf("node.exe"),
            extraDirs = listOf("%ProgramFiles%\\nodejs", "%LOCALAPPDATA%\\Programs\\nodejs", "%APPDATA%\\nvm\\versions\\nmv"),
            windowsInstall = "winget install OpenJS.NodeJS.LTS", macInstall = "brew install node", linuxInstall = "sudo apt install nodejs npm"),
        ToolDef("python", "Python 3", "运行 Python 脚本、pytool", listOf("python", "--version"),
            exeNames = listOf("python.exe", "python3.exe"),
            extraDirs = listOf("%LOCALAPPDATA%\\Programs\\Python", "C:\\Python3*", "%ProgramFiles%\\Python3*", "%USERPROFILE%\\scoop\\apps\\python"),
            windowsInstall = "winget install Python.Python.3.12", macInstall = "brew install python@3.12", linuxInstall = "sudo apt install python3 python3-pip"),
        ToolDef("uv", "uv", "极速 Python 包/环境管理器", listOf("uv", "--version"),
            exeNames = listOf("uv.exe"),
            extraDirs = listOf("%USERPROFILE%\\.local\\bin", "%USERPROFILE%\\.cargo\\bin"),
            windowsInstall = "powershell -c \"irm https://astral.sh/uv/install.ps1 | iex\"", macInstall = "brew install uv", linuxInstall = "curl -LsSf https://astral.sh/uv/install.sh | sh"),
        ToolDef("git", "Git", "版本控制、克隆仓库", listOf("git", "--version"),
            exeNames = listOf("git.exe"),
            extraDirs = listOf("%ProgramFiles%\\Git\\cmd", "%ProgramFiles(x86)%\\Git\\cmd"),
            windowsInstall = "winget install Git.Git", macInstall = "brew install git", linuxInstall = "sudo apt install git"),
        ToolDef("dotnet", ".NET SDK", "构建 .NET 程序", listOf("dotnet", "--version"),
            exeNames = listOf("dotnet.exe"),
            extraDirs = listOf("%ProgramFiles%\\dotnet"),
            windowsInstall = "winget install Microsoft.DotNet.SDK.8", macInstall = "brew install dotnet-sdk", linuxInstall = "sudo apt install dotnet-sdk-8.0"),
        ToolDef("go", "Go", "构建 Go 程序", listOf("go", "version"),
            exeNames = listOf("go.exe"),
            extraDirs = listOf("%ProgramFiles%\\Go\\bin", "%USERPROFILE%\\go\\bin"),
            windowsInstall = "winget install GoLang.Go", macInstall = "brew install go", linuxInstall = "sudo apt install golang-go"),
        ToolDef("rustc", "Rust (rustc)", "编译 Rust", listOf("rustc", "--version"),
            exeNames = listOf("rustc.exe"),
            extraDirs = listOf("%USERPROFILE%\\.cargo\\bin"),
            windowsInstall = "winget install Rustlang.Rustup", macInstall = "brew install rust", linuxInstall = "sudo apt install rustc"),
        ToolDef("cargo", "Cargo", "Rust 包管理器", listOf("cargo", "--version"),
            exeNames = listOf("cargo.exe"),
            extraDirs = listOf("%USERPROFILE%\\.cargo\\bin"),
            windowsInstall = "winget install Rustlang.Rustup", macInstall = "brew install rust", linuxInstall = "sudo apt install cargo"),
        ToolDef("gcc", "GCC / C 编译器", "编译 C/C++", listOf("gcc", "--version"),
            exeNames = listOf("gcc.exe"),
            extraDirs = listOf("%ProgramFiles%\\mingw64\\bin", "C:\\msys64\\mingw64\\bin", "%USERPROFILE%\\scoop\\apps\\mingw"),
            windowsInstall = "winget install MSYS2.MSYS2", macInstall = "brew install gcc", linuxInstall = "sudo apt install gcc g++"),
        ToolDef("cmake", "CMake", "跨平台构建", listOf("cmake", "--version"),
            exeNames = listOf("cmake.exe"),
            extraDirs = listOf("%ProgramFiles%\\CMake\\bin"),
            windowsInstall = "winget install Kitware.CMake", macInstall = "brew install cmake", linuxInstall = "sudo apt install cmake"),
        ToolDef("mvn", "Maven", "Java 项目构建", listOf("mvn", "--version"),
            exeNames = listOf("mvn.cmd"),
            extraDirs = listOf("%ProgramFiles%\\apache-maven*\\bin", "%USERPROFILE%\\scoop\\apps\\maven"),
            windowsInstall = "winget install Apache.Maven", macInstall = "brew install maven", linuxInstall = "sudo apt install maven"),
        ToolDef("gradle", "Gradle", "Java/Kotlin 构建", listOf("gradle", "--version"),
            exeNames = listOf("gradle.bat"),
            extraDirs = listOf("%USERPROFILE%\\.gradle", "%ProgramFiles%\\Gradle\\bin"),
            windowsInstall = "winget install Gradle.Gradle", macInstall = "brew install gradle", linuxInstall = "sudo apt install gradle"),
        ToolDef("docker", "Docker", "容器运行时", listOf("docker", "--version"),
            exeNames = listOf("docker.exe"),
            extraDirs = listOf("%ProgramFiles%\\Docker\\Docker\\resources\\bin"),
            windowsInstall = "winget install Docker.DockerDesktop", macInstall = "brew install --cask docker", linuxInstall = "sudo apt install docker.io"),
        ToolDef("php", "PHP", "运行 PHP 脚本", listOf("php", "--version"),
            exeNames = listOf("php.exe"),
            windowsInstall = "winget install PHP.PHP.8.3", macInstall = "brew install php", linuxInstall = "sudo apt install php-cli"),
        ToolDef("ruby", "Ruby", "运行 Ruby 脚本", listOf("ruby", "--version"),
            exeNames = listOf("ruby.exe"),
            windowsInstall = "winget install RubyInstallerTeam.Ruby.3.3", macInstall = "brew install ruby", linuxInstall = "sudo apt install ruby"),
        ToolDef("pwsh", "PowerShell 7", "跨平台 PowerShell", listOf("pwsh", "--version"),
            exeNames = listOf("pwsh.exe"),
            windowsInstall = "winget install Microsoft.PowerShell", macInstall = "brew install --cask powershell", linuxInstall = "sudo apt install powershell"),
        ToolDef("ffmpeg", "ffmpeg", "音视频处理", listOf("ffmpeg", "-version"),
            exeNames = listOf("ffmpeg.exe"),
            extraDirs = listOf("%USERPROFILE%\\scoop\\apps\\ffmpeg", "C:\\ffmpeg\\bin"),
            windowsInstall = "winget install Gyan.FFmpeg", macInstall = "brew install ffmpeg", linuxInstall = "sudo apt install ffmpeg"),
    )

    private val cache = ConcurrentHashMap<String, ToolStatus>()

    /** AI 工具/BUILD prompt 用：按需探测单个工具（带 5 分钟缓存）。 */
    suspend fun detect(key: String): ToolStatus = withContext(Dispatchers.IO) {
        cache[key]?.let { return@withContext it }
        val def = TOOLS.firstOrNull { it.key == key }
            ?: return@withContext ToolStatus(key, key, "", false, "", "", "")

        val install = currentInstallCommand(def)
        val found = findInstallations(def)
        val primary = found.firstOrNull()
        val companions = when (key) {
            "python" -> primary?.path?.let { probeCompanion(it, listOf("-m", "pip", "--version"), Regex("pip\\s+([\\d.]+)"), "pip") } ?: ""
            "java" -> probeCompanionOnPath("javac", listOf("-version"), Regex("javac\\s+([\\d.]+)"), "javac")
            "node" -> probeCompanionOnPath("npm", listOf("--version"), Regex("([\\d]+\\.[\\d]+\\.[\\d]+)"), "npm")
            else -> ""
        }
        val s = ToolStatus(
            key = key, displayName = def.displayName, description = def.description,
            detected = primary != null,
            version = primary?.version ?: "",
            path = primary?.path ?: "",
            installCommand = install,
            installations = found,
            companions = companions,
        )
        cache[key] = s
        s
    }

    /** 全量探测（并发）。 */
    suspend fun detectAll(): List<ToolStatus> = coroutineScope {
        TOOLS.map { def -> async { detect(def.key) } }.awaitAll()
    }

    /** 只返回检测到的工具（功能页展示用）。 */
    suspend fun detectedOnly(): List<ToolStatus> {
        val all: List<ToolStatus> = detectAll()
        return all.filter { it.detected }
    }

    fun clearCache() { cache.clear() }

    fun currentInstallCommand(def: ToolDef): String {
        val os = DesktopPlatform.nameLower
        return when {
            os.contains("win") -> def.windowsInstall
            os.contains("mac") -> def.macInstall
            else -> def.linuxInstall
        }
    }

    /**
     * 找某个工具的所有安装：先扫 PATH 里全部同名 exe，再扫额外目录。
     * 每个候选跑一次 --version（含超时），按首次出现顺序去重。
     */
    private fun findInstallations(def: ToolDef): List<Installation> {
        val isWin = DesktopPlatform.isWindows
        val candidates = LinkedHashSet<String>()

        // 1) PATH 全扫描
        val pathEnv = System.getenv("PATH") ?: ""
        val sep = if (isWin) ";" else ":"
        pathEnv.split(sep).filter { it.isNotBlank() }.forEach { dir ->
            def.exeNames.forEach { exe ->
                val f = File(dir, exe)
                if (f.isFile) candidates.add(f.absolutePath)
            }
        }

        // 2) 额外目录（支持一层通配符与环境变量）
        def.extraDirs.forEach { raw ->
            expandEnv(raw)?.let { expanded ->
                if (expanded.contains('*')) {
                    val parent = File(expanded.substringBefore('*')).parentFile
                    val pattern = File(expanded).name.substringBefore('*')
                    parent?.listFiles()?.filter { it.isDirectory && it.name.startsWith(pattern) }?.forEach { base ->
                        def.exeNames.map { exe -> File(base, if (isWin) "bin\\$exe" else "bin/$exe") }
                            .filter { it.isFile }.forEach { candidates.add(it.absolutePath) }
                    }
                } else {
                    def.exeNames.forEach { exe ->
                        val f = File(expanded, exe)
                        if (f.isFile) candidates.add(f.absolutePath)
                    }
                }
            }
        }

        // 3) 内置 Python（随安装包分发）优先置顶；gradle run 开发期未打包则不出现。
        val bundledExe = if (def.key == "python") {
            BundledPython.executable()?.takeIf { File(it).isFile }
        } else null
        if (!bundledExe.isNullOrBlank()) {
            val reordered = LinkedHashSet<String>()
            reordered.add(bundledExe)
            candidates.filter { it != bundledExe }.forEach { reordered.add(it) }
            candidates.clear()
            candidates.addAll(reordered)
        }

        // 4) 手工配置路径最高优先级置顶
        val custom = manualPath(def.key)
        if (!custom.isNullOrBlank() && File(custom).isFile) {
            candidates.remove(custom)
            candidates.add(custom)
        }

        val out = ArrayList<Installation>()
        candidates.take(12).forEach { path ->
            val v = probeVersion(path, def.probeCommand.drop(1))
            val src = when {
                path == custom -> "custom"
                path == bundledExe -> "内置"
                else -> "PATH"
            }
            out.add(Installation(path = path, version = v, source = src))
        }
        return out
    }

    /** 用一个已知 exe 路径跑探测命令取版本。 */
    private fun probeVersion(exePath: String, args: List<String>): String = try {
        ProcUtil.runCapture(listOf(exePath) + args)?.firstNonBlankLine() ?: ""
    } catch (_: Exception) { "" }

    /** 用指定可执行文件探测伴随工具版本，返回如 "pip 26.3"。 */
    private fun probeCompanion(
        exe: String, args: List<String>, pattern: Regex, label: String
    ): String = try {
        val result = ProcUtil.runCapture(listOf(exe) + args)
        if (result == null || result.timedOut || result.exitCode != 0) ""
        else pattern.find(result.stdout)?.groupValues?.get(1)?.let { "$label $it" } ?: ""
    } catch (_: Exception) { "" }

    /** 从 PATH 里找伴随工具的可执行文件再探测（javac / npm）。 */
    private fun probeCompanionOnPath(
        exeName: String, args: List<String>, pattern: Regex, label: String
    ): String {
        val isWin = DesktopPlatform.isWindows
        val names = if (isWin) listOf("$exeName.exe", "$exeName.cmd", "$exeName.bat") else listOf(exeName)
        val pathEnv = System.getenv("PATH") ?: ""
        val sep = if (isWin) ";" else ":"
        for (dir in pathEnv.split(sep)) {
            for (n in names) {
                val f = File(dir, n)
                if (f.isFile) {
                    val v = probeCompanion(f.absolutePath, args, pattern, label)
                    if (v.isNotBlank()) return v
                }
            }
        }
        return ""
    }

    /** 供 PythonTools 等读取手工配置路径（避免循环依赖 settings 包）。 */
    var manualPathProvider: (String) -> String? = { null }
    private fun manualPath(key: String): String? = try { manualPathProvider(key) } catch (_: Exception) { null }

    private fun expandEnv(raw: String): String? {
        val isWin = DesktopPlatform.isWindows
        val regex = Regex("%([^%]+)%")
        val expanded = regex.replace(raw) { m -> System.getenv(m.groupValues[1]) ?: m.groupValues[0] }
        return if (expanded.contains('%') && isWin) null else expanded
    }

    /**
     * 机器基础环境摘要（纯 JVM，无子进程）：OS/架构/CPU/内存/磁盘/Java。
     *
     * AI 之前只能看到「装了哪些开发工具」，不知道这台机器是什么系统、多少内存、
     * 剩多少磁盘。这几个数字用 Runtime/File 直接读，零成本，让 AI 判断命令是否适用
     * （比如 Windows 才用 PowerShell、磁盘不够就别下载大文件）。
     */
    private fun buildMachineSummary(): String = buildString {
        val rt = Runtime.getRuntime()
        val mb = 1024L * 1024L
        append("Machine: OS=${System.getProperty("os.name")} ${System.getProperty("os.version")} ")
        append("(${System.getProperty("os.arch")}), Java=${System.getProperty("java.version")}, ")
        append("CPU cores=${rt.availableProcessors()}, JVM max heap=${rt.maxMemory() / mb}MB.\n")
        val roots = File.listRoots()
        if (roots != null && roots.isNotEmpty()) {
            append("Disks: ").append(roots.joinToString("; ") { root ->
                val total = root.totalSpace / (mb * 1024L)
                val free = root.freeSpace / (mb * 1024L)
                "${root.absolutePath} ${free}/${total}GB free"
            }).append("\n")
        }
    }

    /** 系统提示词片段：机器概览 + 已检测到的工具（名称+版本+路径）。 */
    suspend fun buildPromptSection(): String = withContext(Dispatchers.IO) {
        val list = detectedOnly()
        if (list.isEmpty()) return@withContext ""
        buildString {
            append(buildMachineSummary())
            append("Installed development tools on this machine (detected):\n")
            list.forEach { s ->
                append("- ").append(s.displayName)
                if (s.version.isNotBlank()) append(" ").append(s.version)
                append(" @ ").append(s.path)
                if (s.companions.isNotBlank()) append(" (").append(s.companions).append(")")
                if (s.installations.size > 1) append(" (").append(s.installations.size).append(" versions)")
                append("\n")
            }
            append("Use env tool to query details or install missing tools.\n")
        }
    }

    /**
     * 执行安装命令。返回 (成功, 输出)。
     */
    suspend fun install(key: String, onOutput: (String) -> Unit): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val def = TOOLS.firstOrNull { it.key == key }
                ?: return@withContext false to "未知工具：$key"
            val cmd = currentInstallCommand(def)
            if (cmd.isBlank()) return@withContext false to "当前系统无安装命令"

            val isWin = DesktopPlatform.isWindows
            val shell = if (isWin) arrayOf("cmd.exe", "/c", "chcp 65001 >nul && $cmd")
            else arrayOf("sh", "-c", cmd)

            try {
                val pb = ProcessBuilder(*shell)
                pb.redirectErrorStream(true)
                val p = pb.start()
                val output = StringBuilder()
                p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    output.append(line).append("\n")
                    try { onOutput(line) } catch (_: Exception) { }
                }
                val finished = p.waitFor(30, TimeUnit.MINUTES)
                clearCache()
                if (finished) (p.exitValue() == 0) to output.toString().takeLast(3000)
                else { p.destroyForcibly(); false to "安装超时，已中止" }
            } catch (e: Exception) {
                false to "安装失败：${e.message}"
            }
        }
}
