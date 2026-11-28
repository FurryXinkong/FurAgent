package net.xinkong.furagent.system

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.system.TermuxBridge.DELIVERY_WINDOW_MS
import net.xinkong.furagent.system.TermuxBridge.cachedChannel
import net.xinkong.furagent.system.TermuxBridge.detectChannel
import java.io.File
import java.util.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * Termux 深度接入。
 *
 * ## 为什么不能像普通二进制那样「找到路径再执行」
 *
 * 旧代码只在 `/data/data/com.termux/files/usr/bin` 里碰运气找二进制，然后自己
 * `ProcessBuilder` 起进程。这条路走不通：Termux 的 `$PREFIX` 目录属主是
 * `com.termux` 的 uid，FurAgent 用同一个沙盒里的普通进程**读不到、也执行不了**
 * 里面的东西（SELinux + 目录权限双重限制）。所以以前只能要求用户手动指定路径，
 * 指定了也经常跑不起来。
 *
 * ## 正确做法：让 Termux 自己去跑
 *
 * Termux 官方对外提供了一个受支持的接口 —— `com.termux.RUN_COMMAND` 这个
 * Service Action。我们只负责「发 Intent 描述要跑什么」，真正的进程由 Termux
 * 在它自己的 uid、自己的 `$PREFIX` 环境里 fork。于是：
 *
 *  - **不需要用户选路径**：`$PREFIX` / `$PATH` / `$HOME` 都由 Termux 注入，
 *    `python`、`ffmpeg`、`git` 直接按名字调，跟在 Termux 里手打一模一样。
 *  - **能拿到真实结果**：通过 `RUN_COMMAND_PENDING_INTENT` 回传的 Bundle 里
 *    有 `stdout` / `stderr` / `exitCode`，不是「发出去就不管了」。
 *  - **不违反协议**：这是 Termux 文档公开的接口，不需要 root、不需要改 Termux、
 *    不打包、不转分发 Termux 本体。
 *
 * ## 用户唯一需要配合的一件事
 *
 * Termux 出于安全默认禁止外部应用调用它（`allow-external-apps=false`）。
 * 这是 Termux 自己的设计，任何第三方 App 都无法绕过，也不应该绕过。
 * 我们能做的是把这一步压到最低成本：[setupCommand] 生成一行命令，
 * 用户复制 → 粘到 Termux → 回车，一次搞定。
 */
object TermuxBridge {

    /** Termux 主包名。F-Droid 版与 GitHub Release 版共用这个包名。 */
    const val PKG = "com.termux"

    /** 官方对外接口：执行命令的 Service Action。 */
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"

    /** Termux 声明的自定义权限，需要运行时请求。 */
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

    /** 结果回传 Bundle 的 key（Termux 侧常量，不能改）。 */
    private const val EXTRA_RESULT_BUNDLE = "com.termux.RUN_COMMAND_RESULT_BUNDLE"

    // RUN_COMMAND 的入参 key，全部来自 Termux 文档
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
    private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

    /** Termux 固定安装前缀。F-Droid / GitHub Release 版一致，无需用户配置。 */
    const val PREFIX = "/data/data/com.termux/files/usr"

    /**
     * 首选解释器：系统 sh + Termux 注入的环境变量。
     *
     * 为什么不用 `$PREFIX/bin/sh`：那个路径依赖 bootstrap 已经装好，
     * 而 `/system/bin/sh` 一定存在，且 Termux 的 RunCommandService 会把
     * `PREFIX` / `PATH` / `HOME` 一起注入，所以拿到的仍是完整的 Termux 环境。
     */
    private const val SHELL_SYSTEM = "/system/bin/sh"

    /**
     * 探测超时。必须大于 [DELIVERY_WINDOW_MS]，否则观察窗口还没走完就超时了，
     * 拿不到「Termux 没接单」这个确定结论，只能退化成模糊的「超时」。
     */
    private const val PROBE_TIMEOUT_MS = 20_000L

    /** 探测结果缓存，避免每次工具调用都跑一遍完整探测。 */
    @Volatile
    private var cachedProbe: ProbeResult? = null
    @Volatile
    private var cachedProbeAt: Long = 0L
    private const val PROBE_TTL_MS = 60_000L

    data class Status(
        val installed: Boolean,
        val versionName: String,
        /** 是否已授予 `com.termux.permission.RUN_COMMAND` */
        val permissionGranted: Boolean,
        /** allow-external-apps 是否已开启。null 表示还没探测过。 */
        val externalAppsAllowed: Boolean?,
        val shellPath: String,
        val prefix: String,
        /** 探测失败时 Termux 侧返回的原文，用来区分「没执行」和「执行了但没回传」。 */
        val detail: String = "",
    ) {
        // 不再要求 permissionGranted：HTTP 通道根本不需要 RUN_COMMAND 权限。
        // 只有退回 RUN_COMMAND 兜底时才需要，那一步会单独报错，不会静默失败。
        val ready: Boolean get() = installed && externalAppsAllowed == true

        /** 版本是否支持 RUN_COMMAND。解析不出来时按「未知但可能支持」处理，不误拦。 */
        val versionSupported: Boolean get() = versionAtLeast(versionName, MIN_VERSION)
    }

    /**
     * 解析 Termux 版本号并与最低要求比较。
     *
     * 不能用 `toDoubleOrNull()`：`0.118.0` 这种三段式会解析失败，
     * 而它恰恰是新版 Termux 的常见格式。这里只取前两段做整数比较。
     */
    fun versionAtLeast(version: String, min: Double): Boolean {
        val nums = Regex("""(\d+)\.(\d+)""").find(version) ?: return true
        val major = nums.groupValues[1].toIntOrNull() ?: return true
        val minor = nums.groupValues[2].toIntOrNull() ?: return true
        return major + minor / 1000.0 >= min
    }

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val error: String = "",
        val timedOut: Boolean = false,
    ) {
        val ok: Boolean get() = !timedOut && error.isBlank() && exitCode == 0
    }

    private data class ProbeResult(
        val ok: Boolean,
        val shellPath: String,
        val detail: String,
    )

    // region 安装 / 权限状态

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun versionName(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(PKG, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * 检查 RUN_COMMAND 权限。
     *
     * Termux 把这个权限声明为 `dangerous`，所以必须运行时请求。
     * 注意：Termux 没装时 `checkPermission` 会返回 DENIED，这是正常的。
     */
    fun hasPermission(context: Context): Boolean = try {
        context.packageManager.checkPermission(PERMISSION_RUN_COMMAND, context.packageName) ==
                PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
        false
    }

    /**
     * 请求 RUN_COMMAND 权限。
     *
     * 必须在 Activity 上发起（系统权限弹窗需要），所以参数是 Activity 而不是 Context。
     * 调用方拿到 [Activity.RESULT_OK] 后应重新读 [hasPermission]。
     */
    fun requestPermission(activity: Activity, requestCode: Int = REQUEST_CODE_PERMISSION) {
        try {
            if (isInstalled(activity) && !hasPermission(activity)) {
                activity.requestPermissions(arrayOf(PERMISSION_RUN_COMMAND), requestCode)
            }
        } catch (e: Exception) {
            AgentLogger.log("ERR", "请求 Termux 权限失败：${e.message}")
        }
    }

    const val REQUEST_CODE_PERMISSION = 1002

    // endregion

    // region 执行

    /**
     * 共享暂存目录。
     *
     * 这是 FurAgent 与 Termux **唯一**能同时读写的路径：Termux 的 `$HOME`
     * 属主是它的 uid，我们进不去；FurAgent 的私有目录 Termux 也进不去。
     * `/sdcard` 是两者都有的公共区（Termux 侧需执行过 `termux-setup-storage`）。
     *
     * 用它做「文件回传」通道：命令把 stdout/stderr 重定向到这里，我们再读。
     * 这条通道不依赖 PendingIntent，所以即使广播回传坏了也能拿到结果。
     */
    private const val BRIDGE_DIR = "/sdcard/FurAgent/.termux"

    /** Termux 里 RunCommandService 的类名，仅作为显式组件的首选尝试。 */
    private const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"

    /** 支持 RUN_COMMAND 的最低版本。0.109 之前只有旧的 service_execute，不兼容。 */
    private const val MIN_VERSION = 0.109

    /** 文件通道的轮询间隔。 */
    private const val POLL_MS = 200L

    /** Termux 侧实际可用的回传通道。由 [detectChannel] 实测得出，不靠推断。 */
    private enum class Channel { HTTP, FILE, BROADCAST, NONE }

    @Volatile
    private var cachedChannel: Channel? = null
    @Volatile
    private var cachedChannelAt: Long = 0L

    /** [cachedChannel] 对应的人类可读说明，直接拼进错误文案。 */
    @Volatile
    private var channelNote: String = ""

    /**
     * 实测 Termux 到底能不能执行命令、以及能走哪条回传通道。
     *
     * 这一步是整个接入的判据来源。曾经用「输出文件没出现」推断「Termux 没执行」，
     * 那个推断是错的：Termux 完全可能执行了命令，只是它自己**没有 /sdcard 写权限**
     * （Termux 侧没跑过 `termux-setup-storage`），于是 shell 的 `> out` 重定向直接失败，
     * 文件当然不会出现。这两种情况修法完全相反，不能混为一谈。
     *
     * 所以这里用**广播回传**跑一条标记命令，一次问清两件事：
     *  - 广播收得到结果 → Termux 确实执行了（allow-external-apps 生效、版本够）；
     *  - 命令自己报 /sdcard 可不可写 → 决定走文件通道还是广播通道。
     *
     * 广播收不到 → Termux 根本没执行，[Channel.NONE]。
     */
    private suspend fun detectChannel(
        app: Context,
        shellPath: String,
        force: Boolean = false,
    ): Channel {
        val now = System.currentTimeMillis()
        if (!force) {
            cachedChannel?.let { if (now - cachedChannelAt < PROBE_TTL_MS) return it }
        }

        // 优先问本地 HTTP 服务端。它在线就完全不碰 RUN_COMMAND ——
        // 这是唯一能绕开「后台启动前台服务被系统拒绝」的通道。
        if (TermuxHttp.available(app, force = force)) {
            channelNote = "本地 HTTP 服务端在线（127.0.0.1:${TermuxHttp.PORT}）"
            cachedChannel = Channel.HTTP
            cachedChannelAt = now
            return Channel.HTTP
        }

        // 走到这里说明 HTTP 服务端没起来，只能靠 RUN_COMMAND。
        // 这条路的两道门槛现在才检查 —— 放前面会连累 HTTP 通道。
        if (!hasPermission(app)) {
            channelNote = "本地 HTTP 服务端未运行，且未授予 RUN_COMMAND 权限，两条通道都不通。\n" +
                    "推荐：到「设置 → 增强组件」点「复制启动命令」，粘进 Termux 执行一次，" +
                    "之后全程走本地 HTTP，不再需要这个权限。"
            cachedChannel = Channel.NONE
            cachedChannelAt = now
            return Channel.NONE
        }
        val ver = versionName(app)
        if (ver.isNotBlank() && !versionAtLeast(ver, MIN_VERSION)) {
            channelNote = "本地 HTTP 服务端未运行；Termux 版本 $ver 低于 $MIN_VERSION，" +
                    "没有 RUN_COMMAND 接口，兜底通道也不可用。\n" +
                    "请启动本地 HTTP 服务端（设置 → 增强组件 → 复制启动命令），" +
                    "或换成 F-Droid / GitHub Release 版 Termux。"
            cachedChannel = Channel.NONE
            cachedChannelAt = now
            return Channel.NONE
        }

        val marker = "if test -w /sdcard 2>/dev/null; then echo FURAGENT_CH=file; " +
                "else echo FURAGENT_CH=broadcast; fi"
        val r = dispatch(app, shellPath, marker, PROBE_TIMEOUT_MS, background = true, workdir = null)

        val ch = when {
            r.timedOut -> Channel.NONE
            r.stdout.contains("FURAGENT_CH=file") -> Channel.FILE
            r.stdout.contains("FURAGENT_CH=broadcast") -> Channel.BROADCAST
            else -> Channel.NONE
        }

        channelNote = when (ch) {
            Channel.HTTP ->
                "本地 HTTP 服务端在线"
            Channel.FILE ->
                "Termux 能执行命令，且能写 /sdcard（走文件通道）"
            Channel.BROADCAST ->
                "Termux 能执行命令，但写不了 /sdcard（未执行 termux-setup-storage），改走广播回传"
            Channel.NONE -> buildString {
                append("Termux 没有执行命令：Intent 已经送达 com.termux，但 Termux 侧没有返回任何结果。")
                if (r.error.isNotBlank()) append("\nTermux 侧原文：").append(r.error)
                append("\n按顺序排查，不要跳步：\n")
                append("1. allow-external-apps 没有真正生效 —— 跑 termux(op=setup)，把整行命令粘进 Termux 执行；\n")
                append("2. 执行完必须**把 Termux 从最近任务里划掉（或强制停止）再重开**。")
                append("这个开关在 Termux 进程启动时读进内存，termux-reload-settings ")
                append("多数版本只重载样式、不重载属性，只跑它等于没做；\n")
                append("3. 确认 Termux 版本 >= 0.109。Google Play 上的 0.101 没有 RUN_COMMAND 接口，装了也永远不响应；\n")
                append("4. 系统把 Termux 冻结了 —— 设置 → 应用 → Termux → 电池 → 设为「无限制」，并允许后台活动。")
            }
        }

        cachedChannel = ch
        cachedChannelAt = now
        return ch
    }

    /**
     * 在 Termux 环境里执行一条 shell 命令。
     *
     * 按优先级使用三条通道，由 [detectChannel] 实测决定走哪条：
     *
     *  1. **本地 HTTP**（首选）：Termux 里常驻的服务端，`127.0.0.1` 直连。
     *     不触发任何服务启动，因此完全绕开 Android 12+ 对「后台启动前台服务」的限制 ——
     *     那是 RUN_COMMAND 在 Termux 处于后台时永远超时的真正原因。
     *  2. **文件回传**：命令把输出重定向到 `/sdcard/FurAgent/.termux/<id>.out`，
     *     结束码写 `<id>.code`，我们轮询这两个文件。不依赖 PendingIntent 广播。
     *  3. **广播回传**：`RUN_COMMAND_PENDING_INTENT` 回传 Bundle。
     *
     * 第 2、3 条都建立在 RUN_COMMAND 之上，因此只在 Termux 处于前台时可靠。
     * 通道探测失败时返回的错误会明确区分「Termux 没执行」「执行了但没回传」
     * 「服务端没起来」——这三者修法完全不同，不能混为一谈。
     */
    suspend fun run(
        context: Context,
        command: String,
        timeoutMs: Long = 30_000L,
        background: Boolean = true,
        workdir: String? = null,
    ): Result {
        val app = context.applicationContext

        if (!isInstalled(app)) {
            return Result(
                exitCode = -1, stdout = "", stderr = "",
                error = "未安装 Termux。请到「设置 → 增强组件」按指引从官方渠道获取。"
            )
        }
        // 注意：这里不再拦截「没授权 / 版本低」。
        // HTTP 通道既不需要 RUN_COMMAND 权限，也不关心 Termux 版本 ——
        // 在探测通道之前就拦掉，会让已经可用的 HTTP 通道白白失效。
        // 这两项由 detectChannel 在决定退回 RUN_COMMAND 时才检查。

        val shell = SHELL_SYSTEM

        // 先实测：Termux 到底执行不执行、能走哪条回传通道。
        // 不先测就发命令，等于用「超时」去猜故障原因。
        val channel = detectChannel(app, shell)
        if (channel == Channel.NONE) {
            return Result(
                exitCode = -1, stdout = "", stderr = "",
                error = channelNote.ifBlank { "Termux 没有执行命令。" },
                timedOut = true,
            )
        }

        // HTTP 通道：把命令交给常驻服务端，一次往返拿到结果。
        if (channel == Channel.HTTP) {
            val r = TermuxHttp.exec(app, command, timeoutMs, workdir)
            // 只有连接层失败（服务端刚好退出 / 端口变了）才退回 RUN_COMMAND。
            // 命令本身失败（非 0 退出码、stderr 有内容）必须原样返回，
            // 否则一个 rm 失败会被当成通道故障重试，等于执行两次。
            // -2 = 403 token 不匹配，是确定性配置错误，不是瞬时通道故障：
            // 直接返回，不做 invalidate、也不落广播重跑（否则每条命令执行两次）。
            if (r.code == -2) {
                return Result(r.code, r.stdout, r.stderr, r.error, r.timedOut)
            }
            if (r.code < 0 && r.error.isNotBlank() && !r.timedOut) {
                TermuxHttp.invalidate()
                invalidateProbe()
            } else {
                return Result(r.code, r.stdout, r.stderr, r.error, r.timedOut)
            }
        }

        val startedAt = System.currentTimeMillis()
        val fileOutcome = if (channel == Channel.FILE) {
            runViaFile(app, shell, command, timeoutMs, workdir)
        } else {
            // Termux 写不了 /sdcard，文件通道用不了，直接走广播。
            FileRun(null, false, reason = "Termux 写不了 /sdcard，改走广播通道")
        }
        if (fileOutcome.result != null) return fileOutcome.result

        // 文件通道拿到了明确的「Termux 执行了但还没结束」——这是有效信息，
        // 不要再去试广播通道浪费一个超时。
        if (fileOutcome.delivered) {
            return Result(
                exitCode = -1, stdout = fileOutcome.partialOutput, stderr = "",
                error = "命令已下发并开始执行，但在 ${timeoutMs}ms 内没有结束。" +
                        "Termux 端进程不会被强杀，它可能仍在跑。" +
                        "长任务请调大 timeout_ms（装包建议 300000）。",
                timedOut = true,
            )
        }

        // 文件通道这次没拿到结果时，退回广播通道，
        // 并且只给它剩下的预算，不要再来一个完整超时。
        val remaining = (timeoutMs - (System.currentTimeMillis() - startedAt)).coerceAtLeast(5_000L)
        val viaCallback = dispatch(app, shell, command, remaining, background, workdir)
        if (!viaCallback.timedOut) return viaCallback

        // 走到这里说明通道本身是通的（detectChannel 已经实测过 Termux 能执行命令），
        // 只是这次没在预算内跑完。所以不要去动配置，先怀疑超时或网络。
        return Result(
            exitCode = -1, stdout = "", stderr = "",
            error = "命令已交给 Termux，但 ${remaining}ms 内没有返回结果。\n" +
                    "通道本身是通的（${channelNote}），所以不要改 allow-external-apps，先做两件事：\n" +
                    "1. 调大 timeout_ms —— 装包、编译这类命令需要几分钟；\n" +
                    "2. 如果命令要联网，跑 termux(op=net) 确认 Termux 的出网没被系统后台策略限制。",
            timedOut = true,
        )
    }

    /**
     * 文件回传通道。
     *
     * @return result 非 null 表示拿到了完整结果；result 为 null 且 delivered 为 true
     *         表示命令确实开始执行了（输出文件已出现）但没跑完。
     */
    private data class FileRun(
        val result: Result?,
        val delivered: Boolean,
        val partialOutput: String = "",
        /** 通道没能用上的原因，会拼进最终错误里——不能静默退回广播，否则用户看到的还是「超时」。 */
        val reason: String = "",
    )

    /** 判定「Termux 到底接了没有」的观察窗口。超过这个时间连输出文件都没出现，就认定没接。 */
    private const val DELIVERY_WINDOW_MS = 8_000L

    private suspend fun runViaFile(
        app: Context,
        shellPath: String,
        command: String,
        timeoutMs: Long,
        workdir: String?,
    ): FileRun {
        val dir = File(BRIDGE_DIR)
        val noStorage = "FurAgent 无法写入 $BRIDGE_DIR（需在系统设置里授予「所有文件访问」权限）"
        try {
            if (!dir.exists() && !dir.mkdirs()) return FileRun(null, false, reason = noStorage)
        } catch (_: Exception) {
            return FileRun(null, false, reason = noStorage)
        }
        if (!dir.canWrite()) return FileRun(null, false, reason = noStorage)

        sweepBridgeDir(dir)

        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val outFile = File(dir, "$id.out")
        val codeFile = File(dir, "$id.code")

        // 用 `{ ... ; }` 包一层，保证多条命令/管道都被重定向覆盖。
        // 结束码单独写文件：只靠 .out 存在与否分不清「跑完」和「跑到一半」。
        val wrapped = "mkdir -p '$BRIDGE_DIR' 2>/dev/null; " +
                "{ $command ; } > '${outFile.absolutePath}' 2>&1; " +
                $$"echo $? > '$${codeFile.absolutePath}'"

        if (!sendRunCommand(app, shellPath, wrapped, background = true, workdir = workdir, pending = null)) {
            return FileRun(null, false, reason = "无法启动 Termux 的 RUN_COMMAND 服务")
        }

        val start = System.currentTimeMillis()
        val deadline = start + timeoutMs
        // 交付窗口：Termux 接单后一般 100~500ms 就能看到重定向文件被创建。
        // 6 秒还什么都没有，基本可以判定「Intent 没人接」，立刻交给广播通道去判定，
        // 而不是把整段 timeout 都耗在这里。
        val deliveryDeadline = start + minOf(DELIVERY_WINDOW_MS, timeoutMs)
        var delivered = false

        while (System.currentTimeMillis() < deadline) {
            if (codeFile.exists()) {
                val code = codeFile.readText().trim().toIntOrNull() ?: -1
                val out = if (outFile.exists()) outFile.readText() else ""
                try {
                    codeFile.delete()
                    outFile.delete()
                } catch (_: Exception) {
                }
                return FileRun(Result(code, out, ""), true)
            }
            if (!delivered) {
                delivered = outFile.exists()
                if (!delivered && System.currentTimeMillis() >= deliveryDeadline) {
                    // 窗口内没交付，直接放弃这条通道
                    return FileRun(
                        null, false,
                        reason = "Termux 在 ${DELIVERY_WINDOW_MS / 1000} 秒内没有写出输出文件",
                    )
                }
            }
            delay(POLL_MS.milliseconds)
        }

        // 超时：输出文件已经出现说明确实在跑，只是没跑完
        val partial = if (outFile.exists()) {
            try {
                outFile.readText()
            } catch (_: Exception) {
                ""
            }
        } else ""
        val ranAtAll = outFile.exists() || codeFile.exists()
        try {
            codeFile.delete()
            outFile.delete()
        } catch (_: Exception) {
        }
        return FileRun(null, ranAtAll, partial)
    }

    /** 清掉 1 小时前的残留文件，避免共享目录无限膨胀。 */
    private fun sweepBridgeDir(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - 3_600_000L
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    try {
                        f.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 发送 RUN_COMMAND。
     *
     * 先试显式组件（最精确），失败再退回 action + package 解析。
     * 只试一种会在版本差异上翻车：0.109 前后服务类名换过，
     * 而某些 ROM 上显式组件又可能被 package 可见性挡住。
     */
    private fun sendRunCommand(
        app: Context,
        shellPath: String,
        command: String,
        background: Boolean,
        workdir: String?,
        pending: PendingIntent?,
    ): Boolean {
        fun build(): Intent = Intent(ACTION_RUN_COMMAND).apply {
            putExtra(EXTRA_COMMAND_PATH, shellPath)
            putExtra(EXTRA_ARGUMENTS, arrayOf("-c", command))
            putExtra(EXTRA_BACKGROUND, background)
            // 0 = 不切换会话（不打扰用户当前正在看的终端）
            putExtra(EXTRA_SESSION_ACTION, "0")
            putExtra(EXTRA_COMMAND_LABEL, "FurAgent")
            if (pending != null) putExtra(EXTRA_PENDING_INTENT, pending)
            if (!workdir.isNullOrBlank()) putExtra(EXTRA_WORKDIR, workdir)
        }

        // 1) 显式组件
        try {
            val explicit = build().apply { setClassName(PKG, RUN_COMMAND_SERVICE) }
            app.startService(explicit)
            return true
        } catch (e: Exception) {
            AgentLogger.log("SHELL", "Termux 显式组件启动失败，改用 action 解析：${e.message}")
        }
        // 2) action + package
        return try {
            val implicit = build().apply { setPackage(PKG) }
            app.startService(implicit)
            true
        } catch (e: Exception) {
            AgentLogger.log("ERR", "启动 Termux RUN_COMMAND 失败：${e.message}")
            false
        }
    }

    /**
     * 广播回传通道（兜底）。
     */
    private suspend fun dispatch(
        app: Context,
        shellPath: String,
        command: String,
        timeoutMs: Long,
        background: Boolean,
        workdir: String?,
    ): Result {
        // 每个请求一个独立 action，避免并发请求的结果串台。
        // Termux 回传时用的是新建的 Intent（只带 result bundle），
        // 所以我们无法靠 extra 里的 token 匹配，只能靠 action 区分。
        val action = "net.xinkong.furagent.TERMUX_RESULT.${UUID.randomUUID()}"
        val deferred = CompletableDeferred<Bundle?>()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                deferred.complete(intent?.getBundleExtra(EXTRA_RESULT_BUNDLE))
            }
        }

        try {
            // PendingIntent 以创建者（本 App）身份发出广播，所以 NOT_EXPORTED 即可收到，
            // 同时挡住外部 App 伪造结果。
            ContextCompat.registerReceiver(
                app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            AgentLogger.log("ERR", "注册 Termux 结果接收器失败：${e.message}")
            return Result(-1, "", "", "注册结果接收器失败：${e.message}")
        }

        try {
            val resultIntent = Intent(action).setPackage(app.packageName)
            // Termux 会往这个 Intent 里塞 result bundle，所以必须 MUTABLE（API 31+ 强制显式声明）
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            val pending = PendingIntent.getBroadcast(
                app, action.hashCode(), resultIntent, flags
            )

            if (!sendRunCommand(app, shellPath, command, background, workdir, pending)) {
                return Result(
                    -1, "", "",
                    "无法启动 Termux 服务（可能被系统后台限制）。请把 Termux 加入电池优化白名单后重试。"
                )
            }

            val bundle = withTimeoutOrNull(timeoutMs.milliseconds) { deferred.await() }
                ?: return Result(
                    -1, "", "", "等待 Termux 结果超时（${timeoutMs}ms）。",
                    timedOut = true,
                )

            val stdout = bundle.getString("stdout") ?: ""
            val stderr = bundle.getString("stderr") ?: ""
            val exitCode = bundle.getInt("exitCode", -1)
            val errmsg = bundle.getString("errmsg") ?: ""
            val errCode = bundle.getInt("errCode", 0)

            // errCode != 0 表示 Termux 侧拒绝了请求（权限/配置问题），不是命令本身失败
            if (errCode != 0) {
                return Result(
                    exitCode, stdout, stderr,
                    "Termux 拒绝了请求（errCode=$errCode）：${errmsg.ifBlank { "未知原因" }}。"
                )
            }

            return Result(exitCode, stdout, stderr, errmsg)
        } finally {
            try {
                app.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    // endregion

    // region 探测

    /**
     * 探测 Termux 是否真的可用。
     *
     * 「装了 App」和「能用」是两回事，中间还隔着两道门：RUN_COMMAND 权限、
     * allow-external-apps。这里一次跑完，把结论缓存 60 秒。
     */
    suspend fun probe(context: Context, force: Boolean = false): Status {
        val app = context.applicationContext
        val installed = isInstalled(app)
        val granted = hasPermission(app)

        // 只按「装没装」决定要不要探测。没授权也要探 ——
        // 本地 HTTP 通道不需要 RUN_COMMAND 权限，跳过探测会把可用状态误报成不可用。
        if (!installed) {
            return Status(
                installed = false,
                versionName = versionName(app),
                permissionGranted = granted,
                externalAppsAllowed = null,
                shellPath = "",
                prefix = PREFIX,
                detail = "未安装 com.termux",
            )
        }

        val now = System.currentTimeMillis()
        val cached = cachedProbe
        if (!force && cached != null && now - cachedProbeAt < PROBE_TTL_MS) {
            return Status(
                installed = true,
                versionName = versionName(app),
                permissionGranted = true,
                externalAppsAllowed = cached.ok,
                shellPath = cached.shellPath,
                prefix = PREFIX,
                detail = cached.detail,
            )
        }

        // 交给 detectChannel 实测：它用一条标记命令走广播回传，
        // 一次问清「Termux 执行不执行」和「能不能写 /sdcard」两件事。
        val ch = detectChannel(app, SHELL_SYSTEM, force = force)
        val ok = ch != Channel.NONE
        val detail = channelNote
        cachedProbe = ProbeResult(ok, SHELL_SYSTEM, detail)
        cachedProbeAt = now

        return Status(
            installed = true,
            versionName = versionName(app),
            permissionGranted = true,
            externalAppsAllowed = ok,
            shellPath = SHELL_SYSTEM,
            prefix = PREFIX,
            detail = detail,
        )
    }

    /** 清掉探测缓存（用户刚改完配置时调）。 */
    fun invalidateProbe() {
        cachedProbe = null
        cachedProbeAt = 0L
        cachedChannel = null
        cachedChannelAt = 0L
        TermuxHttp.invalidate()
    }

    // endregion

    // region 引导

    /**
     * 开启 allow-external-apps 的一行命令。
     *
     * 为什么不自动写？`~/.termux/termux.properties` 在 Termux 的私有目录里，
     * 属主是 `com.termux` 的 uid。FurAgent 读不到也写不了；Shizuku 拿的是
     * shell(2000) 身份，同样进不去。唯一能写它的就是 Termux 自己 —— 而让它
     * 自己去写的那个接口，恰好又被这个开关挡着。所以只能让用户粘一次。
     *
     * 这不是偷懒，是 Termux 的安全边界，绕过它才是错的。
     *
     * 命令本身做了三件事，每一件都对应一次真实的失败：
     *
     *  1. **先删后写**（`sed -i`）。旧版实现是 `grep -q ... || echo >>`，
     *     只要文件里已有 `allow-external-apps=false`，或者写成
     *     `allow-external-apps = true`（带空格）、`# allow-external-apps=true`
     *     （被注释），grep 就匹配不上，于是再追加一行 `true`。最终文件里同时
     *     存在 true 和 false 两行，谁生效取决于解析顺序 —— 这正是「明明配了
     *     却还是不行」的典型来源。删掉所有旧行再写，结果唯一确定。
     *  2. **回显文件内容**。用户能当场看到 `allow-external-apps=true` 确实在里面，
     *     不用再跑 `cat` 去猜。
     *  3. **提醒划掉重开**。这个开关是 Termux 进程启动时读进内存的，
     *     `termux-reload-settings` 在多数版本上只重载样式、不重载属性，
     *     必须让进程重启一次才真正生效。
     */
    fun setupCommand(context: Context): String = TermuxHttp.bootstrapCommand(context)

    /**
     * 旧通道（RUN_COMMAND）需要的配置命令，作为兜底保留。
     *
     * 只有在 HTTP 服务端没起来时才会用到它。注意它本身并不可靠：
     * `RunCommandService` 最后一步是 `startForegroundService`，Android 12+ 会拒绝
     * 后台应用的这次启动，命令于是永远不执行、结果也永远回不来 —— 表现就是「配置全对
     * 但一直超时」。所以这条路只在 Termux 处于前台时可信。
     */
    fun externalAppsCommand(): String = buildString {
        append("mkdir -p ~/.termux; ")
        // 删除任何形式的旧配置行（含空格、含注释），再写入唯一一行
        append("sed -i '/^[[:space:]]*#\\?[[:space:]]*allow-external-apps[[:space:]]*=/d' ")
        append("~/.termux/termux.properties 2>/dev/null; ")
        append("echo 'allow-external-apps=true' >> ~/.termux/termux.properties; ")
        append("termux-reload-settings >/dev/null 2>&1; ")
        append("echo '===== ~/.termux/termux.properties ====='; ")
        append("cat ~/.termux/termux.properties; ")
        append("echo '======================================='; ")
        append("echo '看到上面有 allow-external-apps=true 就成了。'; ")
        append("echo '接下来：把 Termux 从最近任务里划掉（或强制停止），再重新打开一次。'")
    }

    /** 打开 Termux 主界面，方便用户粘贴上面的命令。 */
    fun launchTermux(context: Context): Boolean = try {
        val intent = context.packageManager.getLaunchIntentForPackage(PKG)
        if (intent == null) {
            false
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }
    } catch (e: Exception) {
        AgentLogger.log("ERR", "打开 Termux 失败：${e.message}")
        false
    }

    /**
     * 用 uid 2000（Shizuku shell）通过 `run-as com.termux` 自动拉起本地 HTTP 服务。
     *
     * 背景：用户指出 Termux 是个例外——在不少设备上 `run-as com.termux` 能成功进入
     * Termux 私有目录（尤其 beta / 自编译 / 部分 OEM 的 release 构建），从而在**不 root**
     * 的前提下以 Termux 身份执行命令。这与普通 release 应用不同，值得实际探测而不是
     * 想当然否定。
     *
     * 流程：
     *  1. 探测：`run-as com.termux id -u`，拿到纯数字 uid 即视为可用；
     *  2. 执行：以 run-as 切到 Termux uid，显式导出 Termux 的 HOME/PREFIX/PATH，
     *     再跑 bootstrapCommand（装 python、写 server.py、nohup 起服务）；
     *  3. 判定：以 **HTTP 端口是否上线** 为唯一成功判据（后台 nohup 的 stdout 不一定回得来）。
     *
     * 全程走 Shizuku 的 shell(2000)，不引入 root、不改 Manifest。探测失败就如实返回，
     * 让上层降级到剪贴板方案。
     */
    suspend fun tryBootstrapViaRunAs(context: Context): RunAsBootstrapResult {
        if (!ShizukuHelper.isAvailable() || !ShizukuHelper.hasPermission()) {
            return RunAsBootstrapResult(false, "Shizuku 不可用，无法尝试 run-as")
        }
        if (!isInstalled(context)) {
            return RunAsBootstrapResult(false, "未安装 Termux")
        }

        // 探测：run-as 是否对这个 Termux 生效。成功时输出纯数字 uid。
        val probe = withContext(kotlinx.coroutines.Dispatchers.IO) {
            ShizukuHelper.executeCommand("run-as $PKG id -u", timeoutSeconds = 10)
        }
        val uid = probe.trim().lines().lastOrNull()?.trim().orEmpty()
        if (uid.toIntOrNull() == null) {
            return RunAsBootstrapResult(
                false,
                "run-as com.termux 不可用（返回：${probe.trim().take(120)}）。" +
                        "此 Termux 构建不是 debuggable，或系统限制了 run-as。"
            )
        }

        // 执行 bootstrap：base64 传命令避免引号嵌套被吞；显式设置 Termux 环境。
        val bootstrap = TermuxHttp.bootstrapCommand(context)
        val b64 = android.util.Base64.encodeToString(
            bootstrap.toByteArray(), android.util.Base64.NO_WRAP
        )
        // PREFIX = /data/data/com.termux/files/usr，HOME = /data/data/com.termux/files/home
        val inner = "export HOME=/data/data/$PKG/files/home; " +
                "export PREFIX=$PREFIX; " +
                "export PATH=\$PREFIX/bin:\$PATH; " +
                "cd \$HOME; " +
                "echo '$b64' | base64 -d | sh"
        val runCmd = "run-as $PKG sh -c '$inner'"
        AgentLogger.log("TOOL", "run-as bootstrap 探测成功 uid=$uid，开始自动拉起服务")
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            ShizukuHelper.executeCommand(runCmd, timeoutSeconds = 120)
        }

        // 以端口上线为唯一判据
        delay(1_500L.milliseconds)
        val online = TermuxHttp.available(context, force = true)
        return if (online) {
            RunAsBootstrapResult(true, "已通过 run-as(uid $uid) 自动拉起 Termux 本地 HTTP 服务，全程无需手动。")
        } else {
            RunAsBootstrapResult(false, "run-as 执行了 bootstrap 但 HTTP 未上线（Termux 可能被系统冻结或 python 未装成功）。")
        }
    }

    data class RunAsBootstrapResult(val success: Boolean, val message: String)

    /**
     * 用 Shizuku shell(uid 2000，实测有 inet 组) 起 HTTP 服务端。
     * 服务 fork 的子进程继承 shell 的完整 groups，DNS 正常——替代丢组的 run-as 路径。
     * 起完以【HTTP 在线 + DNS 实测健康】为判据：任一不满足即失败，交给上层降级。
     */
    suspend fun tryBootstrapViaShell(context: Context): RunAsBootstrapResult {
        if (!ShizukuHelper.isAvailable() || !ShizukuHelper.hasPermission()) {
            return RunAsBootstrapResult(false, "Shizuku 不可用")
        }
        val cmd = TermuxHttp.shellBootstrapCommand(context)
        AgentLogger.log("TOOL", "shell bootstrap：用 uid2000 shell 起服务（带 inet 组）")
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            ShizukuHelper.executeCommand(cmd, timeoutSeconds = 30)
        }
        delay(1_500L.milliseconds)
        if (!TermuxHttp.available(context, force = true)) {
            return RunAsBootstrapResult(false, "shell 起服务后 HTTP 未上线")
        }
        if (!isDnsHealthy(context)) {
            return RunAsBootstrapResult(false, "shell 起服务后 HTTP 在线但 DNS 仍失败（groups 未继承到位）")
        }
        return RunAsBootstrapResult(true, "已用 uid2000 shell（含 inet 组）启动服务，DNS 实测正常。")
    }

    /**
     * 实测服务的 DNS 解析是否健康。
     *
     * 背景（2026-11-17 实测）：HTTP 服务端端口在线、命令能执行、退出码 0，
     * 但因为服务端进程 groups 缺 inet，它 fork 的子进程全部解析不了域名
     * （ping unknown host / curl code 6 / pkg 镜像不可达）。只看端口在线会误报「可用」，
     * 所以在线后必须真的解析一次域名才算健康。
     *
     * 用 python 的 getaddrinfo（走 libc resolver，与 ping/curl/pkg 同路径），
     * 不用自带 DNS 客户端的 dig/nslookup——后者正常但不能代表 libc 健康。
     */
    suspend fun isDnsHealthy(context: Context): Boolean {
        if (!TermuxHttp.available(context, force = true)) return false
        val probe = "python -c 'import socket; socket.getaddrinfo(\"www.baidu.com\", 80)' 2>/dev/null && echo DNS_OK"
        val r = TermuxHttp.exec(context, probe, timeoutMs = 8_000L)
        return r.stdout.contains("DNS_OK")
    }

    // endregion

    // region 常用命令

    /**
     * 装包。`pkg install -y` 会先自动 `apt update`，但首次可能因源未同步失败，
     * 所以失败时补一次 `pkg update` 再试。
     */
    suspend fun installPackages(
        context: Context,
        packages: List<String>,
        timeoutMs: Long = 300_000L,
    ): Result {
        val list = packages.filter { it.isNotBlank() }
        if (list.isEmpty()) return Result(-1, "", "", "未指定要安装的包")
        val cmd = "pkg install -y " + list.joinToString(" ")
        val first = run(context, cmd, timeoutMs)
        if (first.ok) return first
        val updated = run(context, "pkg update -y && $cmd", timeoutMs)
        return if (updated.ok) updated else first
    }

    // endregion
}
