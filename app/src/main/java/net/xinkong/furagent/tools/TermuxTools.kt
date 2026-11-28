package net.xinkong.furagent.tools

import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.core.ConfirmationBroker
import net.xinkong.furagent.data.AppSettings
import net.xinkong.furagent.system.AndroidClipboard
import net.xinkong.furagent.system.TermuxBridge
import net.xinkong.furagent.system.TermuxHttp
import org.json.JSONArray
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * Termux 工具（`termux`）。
 *
 * 与 `execute_shell` 是两条独立通道，职责不重叠：
 *
 * | | execute_shell | termux |
 * |---|---|---|
 * | 身份 | shell (uid 2000)，经 Shizuku | Termux 自己的 uid |
 * | 环境 | 系统 shell，PATH 是系统的 | Termux 的 `$PREFIX` / `$PATH` / `$HOME` |
 * | 能干什么 | 改系统设置、读系统状态、am/pm 等 | python / ffmpeg / git / node / gcc… |
 * | 路径 | 需要绝对路径 | 直接写程序名 |
 *
 * 所以这里刻意**不**提供路径参数：一旦允许用户填路径，就等于把 Termux 的
 * 环境管理责任转嫁给用户，而 $PREFIX 本来就由 Termux 自己维护。命令在
 * Termux 里跑，PATH 天然是对的。
 */
object TermuxTools {

    val TOOLS = setOf("termux")

    suspend fun execute(
        name: String, args: JSONObject, context: Context, settings: AppSettings
    ): String {
        if (name != "termux") return "未实现的 Termux 工具：$name"
        return when (args.optString("op", "").lowercase()) {
            "status" -> doStatus(context)
            "run" -> doRun(args, context, settings)
            "run_py" -> doRunPy(args, context, settings)
            "install_pkg" -> doInstall(args, context, settings)
            "setup" -> doSetup(context)
            "auto_setup" -> doAutoSetup(context)
            else -> "失败：op 只能是 status / run / run_py / install_pkg / setup / auto_setup"
        }
    }

    private suspend fun doStatus(context: Context): String {
        val st = TermuxBridge.probe(context, force = true)
        val sb = StringBuilder()
        sb.append("Termux 状态\n")
        sb.append("· 安装：").append(
            if (st.installed) "已安装${if (st.versionName.isNotBlank()) "（${st.versionName}）" else ""}"
            else "未安装"
        ).append("\n")
        sb.append("· RUN_COMMAND 权限：").append(
            if (st.permissionGranted) "已授予" else "未授予"
        ).append("\n")
        // 这一行必须写「实测结果」，不能写「配置项开关」。
        // 之前写的是 allow-external-apps，但 false 的真实含义是「Termux 没有应答」，
        // 原因可能是开关没开、版本太老、也可能只是被系统冻结了 —— 混成一句话会误导排查。
        sb.append("· 实测能否执行命令：").append(
            when (st.externalAppsAllowed) {
                true -> "能（Termux 已应答）"
                false -> "**不能**（Intent 已送达 com.termux，但 Termux 侧没有任何回应）"
                null -> "未检测（前置条件未满足）"
            }
        ).append("\n")
        if (st.externalAppsAllowed == true && st.detail.isNotBlank()) {
            sb.append("· 回传通道：").append(st.detail.trim()).append("\n")
        }
        if (st.installed) {
            sb.append("· 本地 HTTP 服务端：").append(
                if (TermuxHttp.available(context, force = true))
                    "在线（127.0.0.1:${TermuxHttp.PORT}），这是首选通道"
                else "未运行（会退回 RUN_COMMAND；Termux 在后台时那条路会被系统拦住）"
            ).append("\n")
        }
        if (st.installed) {
            sb.append("· 版本是否支持 RUN_COMMAND：").append(
                if (st.versionName.isBlank()) "无法读取版本号"
                else if (st.versionSupported) "是（需 >= 0.109）"
                else "**否**（${st.versionName} < 0.109，此版本没有 RUN_COMMAND 接口）"
            ).append("\n")
        }
        sb.append("· 前缀：").append(st.prefix).append("\n")

        if (st.ready) {
            sb.append("· 结论：可用，可直接 op=run 执行命令。\n")
            // 一次探测四件事：解释器、常用工具、共享存储、出网。
            // 共享存储这一项很关键——FurAgent 写不进 Termux 私有目录，
            // 两边交换文件只能走 /sdcard，而 /sdcard 需要用户在 Termux 里
            // 执行过 termux-setup-storage 才能访问。
            // 出网单独列出来：后台被限制联网时命令会静默超时，
            // 不先测一下，AI 会把它误判成「命令写错了」。
            val env = TermuxBridge.run(
                context,
                $$"echo \"shell=$SHELL\"; echo \"pwd=$(pwd)\"; " +
                        "test -w /sdcard && echo \"storage=/sdcard 可读写\" || echo \"storage=/sdcard 不可访问（需在 Termux 执行 termux-setup-storage）\"; " +
                        "if command -v curl >/dev/null 2>&1; then " +
                        $$"c=$(curl -s -m 5 -o /dev/null -w '%{http_code}' https://www.gstatic.com/generate_204 2>/dev/null); " +
                        $$"echo \"net=$c\"; else echo \"net=unknown(无 curl)\"; fi; " +
                        "command -v python python3 git node 2>/dev/null || true",
                timeoutMs = 20_000,
            )
            if (env.stdout.isNotBlank()) {
                sb.append("\n环境探测：\n").append(env.stdout.trim())
                val netCode = Regex("""net=(\S+)""").find(env.stdout)?.groupValues?.get(1) ?: ""
                if (netCode == "000" || netCode.startsWith("unknown")) {
                    sb.append("\n\n⚠ 出网异常。这是系统对 Termux 的后台联网限制，" +
                            "到「设置 → 应用 → Termux」检查后台数据 / 流量节省 / 电池优化开关。")
                }
                // Termux 侧能不能写 /sdcard，决定了能不能用「文件回传」这条更稳的通道。
                // 不能写不代表不能用，只是结果只能靠广播回传，长任务更容易丢。
                if (env.stdout.contains("storage=/sdcard 不可访问")) {
                    sb.append("\n\n⚠ Termux 自己没有 /sdcard 写权限，文件回传通道不可用（只能走广播）。")
                    sb.append("让用户在 Termux 里执行一次 termux-setup-storage 即可，")
                    sb.append("这不是必须的 —— 命令本身照常能跑。")
                }
            }
        } else {
            sb.append("\n结论：还不能用。缺的是：\n")
            if (!st.installed) {
                sb.append("  1. 安装 Termux —— 让用户到「设置 → 增强组件」从官方渠道获取，")
                    .append("提醒不要装 Google Play 版（已停更）。\n")
            } else {
                if (!st.versionSupported) {
                    sb.append("  1. 换版本 —— 当前 ${st.versionName} 没有 RUN_COMMAND 接口。")
                        .append("Google Play 上的 0.101 停更于此，必须换成 F-Droid 或 GitHub Release 版。\n")
                }
                if (!st.permissionGranted) {
                    sb.append("  2. 授予 RUN_COMMAND 权限 —— 在「设置 → 增强组件」点「授权运行权限」。\n")
                }
                if (st.externalAppsAllowed == false) {
                    sb.append("  3. allow-external-apps —— 把 op=setup 返回的那行命令整行粘进 Termux 执行，")
                        .append("**然后把 Termux 从最近任务里划掉重开一次**（该开关在进程启动时读取，")
                        .append("只执行 termux-reload-settings 常常不生效）。\n")
                    sb.append("  4. 电池与后台 —— 设置 → 应用 → Termux → 电池 → 设为「无限制」，")
                        .append("并允许后台活动。系统冻结 Termux 时，表现和「没配好」完全一样。\n")
                }
            }
            sb.append("不要尝试自己去找 Termux 的安装路径或改配置文件，那些目录第三方 App 没有权限。\n")
            if (st.detail.isNotBlank()) {
                sb.append("\n诊断原文（Termux 侧返回）：\n").append(st.detail.trim())
            }
        }
        return sb.toString().trim()
    }

    private suspend fun doRun(
        args: JSONObject, context: Context, settings: AppSettings
    ): String {
        val command = args.optString("command", "").trim()
        if (command.isBlank()) return "失败：未提供 command"
        val timeout = args.optInt("timeout_ms", 60_000).coerceIn(1_000, 900_000).toLong()
        val background = args.optBoolean("background", true)
        val workdir = args.optString("workdir", "").trim().ifBlank { null }

        // 与 execute_shell 共用同一套护栏：不能因为换了执行通道就绕过删除拦截。
        SystemTools.detectDestructiveShell(command)?.let { return it }

        if (settings.requireConfirmShell) {
            val preview = if (command.length > 300) command.take(300) + "..." else command
            val approved = ConfirmationBroker.request(
                "Termux 执行命令确认",
                "AI 请求在 Termux 里执行以下命令：\n\n$preview\n\n是否允许？"
            )
            if (!approved) return "User rejected the command execution"
        }

        AgentLogger.log("SHELL", "Termux 执行：${command.take(200)}")
        val r = TermuxBridge.run(context, command, timeout, background, workdir)
        AgentLogger.log("SHELL", "Termux 结束：exit=${r.exitCode}")

        if (r.error.isNotBlank()) {
            return buildString {
                append("失败：").append(r.error)
                if (r.stdout.isNotBlank()) append("\n\n已收到的 stdout：\n").append(r.stdout)
                if (r.stderr.isNotBlank()) append("\n\n已收到的 stderr：\n").append(r.stderr)
            }
        }

        return buildString {
            append("退出码：").append(r.exitCode).append("\n")
            if (r.stdout.isNotBlank()) append("stdout:\n").append(r.stdout.trimEnd()).append("\n")
            if (r.stderr.isNotBlank()) append("\nstderr:\n").append(r.stderr.trimEnd()).append("\n")
            if (r.stdout.isBlank() && r.stderr.isBlank()) append("(无输出)")
        }.trimEnd()
    }

    /**
     * 在 Termux 里直接跑 Python：code=内联代码，或 path=.py 文件。
     *
     * 优先走本地 HTTP 的 mode=py/pyfile（省一轮落盘、无引号转义问题）；
     * HTTP 没起时降级为 RUN_COMMAND 通道，用 heredoc 把代码喂给 stdin，
     * 这样两条通道能力一致 —— 不会因为服务端没启动就"这个功能用不了"。
     */
    private suspend fun doRunPy(
        args: JSONObject, context: Context, settings: AppSettings
    ): String {
        val code = args.optString("code", "").trim()
        val path = args.optString("path", "").trim()
        if (code.isBlank() && path.isBlank()) return "失败：未提供 code 或 path"
        val timeout = args.optInt("timeout_ms", 60_000).coerceIn(1_000, 900_000).toLong()

        // 内联代码里的删除类命令同样要拦，不能因为换了 mode 就绕过护栏。
        if (code.isNotBlank()) {
            SystemTools.detectDestructiveShell(code)?.let { return it }
        }
        if (settings.requireConfirmShell) {
            val preview = (code.ifBlank { "运行脚本文件：$path" })
                .let { if (it.length > 300) it.take(300) + "..." else it }
            val approved = ConfirmationBroker.request(
                "Termux 执行 Python 确认",
                "AI 请求在 Termux 里执行以下 Python：\n\n$preview\n\n是否允许？"
            )
            if (!approved) return "User rejected the execution"
        }

        // 首选本地 HTTP 通道。
        if (TermuxHttp.available(context, force = true)) {
            AgentLogger.log("SHELL", "Termux Python(code=${code.isNotBlank()}, path=$path)")
            val r = if (code.isNotBlank())
                TermuxHttp.runCode(context, code, timeout)
            else
                TermuxHttp.runPyFile(context, path, timeout)
            if (r.error.isNotBlank()) return "失败：${r.error}"
            return buildString {
                append("退出码：").append(r.code).append("\n")
                if (r.stdout.isNotBlank()) append("stdout:\n").append(r.stdout.trimEnd()).append("\n")
                if (r.stderr.isNotBlank()) append("\nstderr:\n").append(r.stderr.trimEnd()).append("\n")
                if (r.stdout.isBlank() && r.stderr.isBlank()) append("(无输出)")
            }.trimEnd()
        }

        // 降级：RUN_COMMAND 通道。内联代码用 base64 传递，避免 heredoc 的引号/换行踩坑。
        if (code.isNotBlank()) {
            val b64 = android.util.Base64.encodeToString(code.toByteArray(), android.util.Base64.NO_WRAP)
            val sh = "echo '$b64' | base64 -d | ${TermuxBridge.PREFIX}/bin/python3 -"
            val r = TermuxBridge.run(context, sh, timeout, background = false)
            if (r.error.isNotBlank()) return "失败：${r.error}\n（本地 HTTP 未运行，已走 RUN_COMMAND 兜底；建议先 op=auto_setup）"
            return buildString {
                append("退出码：").append(r.exitCode).append("（经 RUN_COMMAND 兜底）\n")
                if (r.stdout.isNotBlank()) append("stdout:\n").append(r.stdout.trimEnd()).append("\n")
                if (r.stderr.isNotBlank()) append("\nstderr:\n").append(r.stderr.trimEnd()).append("\n")
            }.trimEnd()
        }
        // path 由 AI 提供，直接拼进单引号 shell 时路径含 ' 会命令注入。
        // 改为把「解码路径并 run_path」这段脚本整体 base64 走 stdin，路径不进 shell。
        val pathB64 = android.util.Base64.encodeToString(path.toByteArray(), android.util.Base64.NO_WRAP)
        val runner = "import base64,runpy;runpy.run_path(base64.b64decode('$pathB64').decode())"
        val runnerB64 = android.util.Base64.encodeToString(runner.toByteArray(), android.util.Base64.NO_WRAP)
        val r = TermuxBridge.run(context, "echo '$runnerB64' | base64 -d | ${TermuxBridge.PREFIX}/bin/python3 -", timeout, background = false)
        if (r.error.isNotBlank()) return "失败：${r.error}"
        return "退出码：${r.exitCode}（经 RUN_COMMAND 兜底）\n${r.stdout}".trimEnd()
    }

    private suspend fun doInstall(
        args: JSONObject, context: Context, settings: AppSettings
    ): String {
        val arr: JSONArray? = args.optJSONArray("packages")
        val pkgs = when {
            arr != null -> (0 until arr.length()).map { arr.optString(it, "") }
            else -> args.optString("packages", "").split(' ', ',')
        }.map { it.trim() }.filter { it.isNotBlank() }

        if (pkgs.isEmpty()) return "失败：未提供 packages"
        // 包名只允许 apt 合法字符，避免被拼进 shell 变成任意命令
        val bad = pkgs.firstOrNull { !Regex("^[A-Za-z0-9._+-]+$").matches(it) }
        if (bad != null) return "失败：包名 \"$bad\" 含有非法字符"

        if (settings.requireConfirmShell) {
            val approved = ConfirmationBroker.request(
                "Termux 安装软件包确认",
                "AI 请求在 Termux 里安装以下包：\n\n${pkgs.joinToString(" ")}\n\n是否允许？"
            )
            if (!approved) return "User rejected the installation"
        }

        val timeout = args.optInt("timeout_ms", 300_000).coerceIn(10_000, 900_000).toLong()
        val r = TermuxBridge.installPackages(context, pkgs, timeout)
        if (r.error.isNotBlank()) return "失败：${r.error}"
        return buildString {
            append("退出码：").append(r.exitCode).append("\n")
            // 装包输出很长，只留尾部 2000 字，避免一次塞爆上下文
            val out = (r.stdout + "\n" + r.stderr).trim()
            append(if (out.length > 2000) "…" + out.takeLast(2000) else out)
        }.trimEnd()
    }

    /**
     * 自动拉起 Termux 本地 HTTP 服务——把「手动跑脚本」压到架构允许的极限。
     *
     * 决策顺序（越靠前手动越少）：
     *  1. HTTP 已在线 → 直接可用，零手动；
     *  2. 未安装/版本太老 → 无法自动，引导安装（这一步谁都替不了）；
     *  3. 已授予 RUN_COMMAND 权限 → 用它自动执行 bootstrap 脚本，
     *     成功后等服务上线 → 零手动；
     *  4. 都不行 → 自动把启动命令复制到剪贴板 + 打开 Termux，
     *     用户只需粘贴回车一次（Android 沙盒决定了这一次无法省掉：
     *     第三方 App 不能以 Termux 的 uid 起进程，也进不去它的私有目录）。
     *
     * 任何情况下都不再让 AI 自己去读配置文件 / 拼安装路径——那些目录无权限，
     * 正是过去体验最差的地方。
     */
    private suspend fun doAutoSetup(context: Context): String {
        // 1. 端口在线 ≠ 可用：必须实测 DNS。
        //    实测踩坑：服务端在线、命令退出码 0，但 groups 缺 inet 导致域名全解析不了。
        if (TermuxHttp.available(context, force = true)) {
            if (TermuxBridge.isDnsHealthy(context)) {
                return "Termux 本地 HTTP 服务在线且 DNS 正常（127.0.0.1:${TermuxHttp.PORT}），可直接 op=run 执行命令。"
            }
            AgentLogger.log("ERR", "auto_setup：HTTP 在线但 DNS 解析失败，服务进程 groups 缺 inet，用 uid2000 shell 重建")
            // 实测根因（2026-11-17，ADB shell 干净环境定案）：server 由 run-as 从空 groups 继承，
            // 缺 inet(3003)→连不上 dnsproxyd；而 Shizuku shell(uid 2000) 有完整 groups（含 3003）。
            // 修法：用 shell 起服务端（脚本放 /sdcard 共享区，python 用 Termux 绝对路径），
            // 它 fork 的子进程继承 inet 组，DNS 正常。不引入 root。
            val viaShell = TermuxBridge.tryBootstrapViaShell(context)
            if (viaShell.success) {
                return viaShell.message + " 现在可直接 op=run 执行命令。"
            }
            AgentLogger.log("ERR", "shell bootstrap 未成功：${viaShell.message}，降级到手动")
            return fallbackToManual(
                context,
                "本地服务端 DNS 解析失败（groups 缺 inet），自动用 shell 重建也未成功（${viaShell.message}）。\n\n" +
                        "请在 Termux 前台手动重启一次服务（前台会话 fork 出来的进程带完整网络权限）。命令已复制，粘贴回车即可。"
            )
        }

        // 2. 前置条件
        if (!TermuxBridge.isInstalled(context)) {
            return "失败：未安装 Termux。请到「设置 → 增强组件」从 F-Droid 或 GitHub Release 安装（不要 Google Play 版）。装好后重新调用 auto_setup，我会自动继续。"
        }

        // 3. 先用 uid 2000 的 run-as 尝试——不少 Termux 构建允许 shell run-as 进去，
        //    这样连 RUN_COMMAND 权限都不需要，真正全自动（且不引入 root）。
        val runAs = TermuxBridge.tryBootstrapViaRunAs(context)
        if (runAs.success) {
            return runAs.message + " 现在可直接 op=run 执行命令。"
        }
        AgentLogger.log("TOOL", "run-as 自动拉起未成功：${runAs.message}")

        // 4. 有 RUN_COMMAND 权限 → 自动执行 bootstrap
        if (TermuxBridge.hasPermission(context)) {
            val cmd = TermuxBridge.setupCommand(context)
            AgentLogger.log("TOOL", "auto_setup：尝试用 RUN_COMMAND 自动执行 bootstrap")
            val r = TermuxBridge.run(context, cmd, timeoutMs = 90_000L, background = true)
            // bootstrap 会 nohup 起服务；run 的 stdout 未必回得来（后台会话），
            // 所以以「端口是否上线」为唯一判据，而不是看退出码。
            kotlinx.coroutines.delay(1_500L.milliseconds)
            if (TermuxHttp.available(context, force = true)) {
                return "已自动启动 Termux 本地 HTTP 服务（127.0.0.1:${TermuxHttp.PORT}），全程无需手动。现在可直接 op=run 执行命令。"
            }
            // RUN_COMMAND 执行了但服务没起来：回显诊断，仍给手动兜底
            val detail = (r.stdout + "\n" + r.stderr).trim().takeLast(500)
            return fallbackToManual(context, "RUN_COMMAND 已发出但服务未上线（Termux 可能在后台被系统拦住启动服务）。" +
                    if (detail.isNotBlank()) "\nTermux 侧输出：$detail" else "")
        }

        // 5. 都不行 → 复制 + 打开，手动一次
        return fallbackToManual(context,
            "run-as 与 RUN_COMMAND 都无法自动拉起服务（${runAs.message}）。")
    }

    /** 兜底：把启动命令复制到剪贴板并打开 Termux，用户只需粘贴回车一次。 */
    private fun fallbackToManual(context: Context, reason: String): String {
        val cmd = TermuxBridge.setupCommand(context)
        val copied = try { AndroidClipboard.copy(context, cmd, "Termux 启动命令"); true } catch (_: Exception) { false }
        val launched = TermuxBridge.launchTermux(context)
        return buildString {
            append(reason).append("\n\n")
            if (copied) append("启动命令已复制到剪贴板。")
            if (launched) append("已为你打开 Termux。")
            append("你只需在 Termux 里长按粘贴、回车一次，服务就会常驻在 127.0.0.1:${TermuxHttp.PORT}，")
            append("之后我全程自动执行，不再需要你碰它。\n\n")
            if (!copied) {
                append("启动命令（请手动复制）：\n\n").append(cmd).append("\n\n")
            }
            append("说明：这一步无法由我直接完成——Android 不允许第三方 App 以 Termux 的身份运行命令，")
            append("它的私有目录我也进不去。这是系统的安全边界，不是偷懒。执行完回到这里重新调用 auto_setup 确认。")
        }.trimEnd()
    }

    private fun doSetup(context: Context): String = buildString {
        val installed = TermuxBridge.isInstalled(context)
        val granted = TermuxBridge.hasPermission(context)
        if (!installed) {
            append("未安装 Termux。请到「设置 → 增强组件」从官方渠道获取（F-Droid 或 GitHub Release，")
            append("不要用 Google Play 版）。装好后回来点「授权运行权限」。")
            return@buildString
        }
        append("把下面这一整行复制到 Termux 里回车执行。它会装 python（如果还没有）、")
        append("写好服务端脚本并常驻在 127.0.0.1:${TermuxHttp.PORT}，最后自己 curl 一次做自检：\n\n")
        append(TermuxBridge.setupCommand(context))
        append("\n\n为什么必须由你来粘这一次：FurAgent 和 Shizuku 都无法以 Termux 的 uid 起进程")
        append("（run-as 只对 debuggable 应用有效）。这是唯一需要手动的一步，之后全部走本地 HTTP，")
        append("不再依赖 RUN_COMMAND，也就不再受「后台启动前台服务被系统拒绝」的影响。")
        if (!granted) {
            append("\n\nRUN_COMMAND 权限没授予也不影响这条路，它只是兜底通道才需要。")
        }
    }
}
