package net.xinkong.furagent.system

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.core.AgentLogger
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil

/**
 * Termux 本地 HTTP 通道。
 *
 * ## 为什么在 RUN_COMMAND 之外还要这一条
 *
 * `RunCommandService` 的最后一步是 `startForegroundService(execIntent)`。Android 12+
 * 对后台启动前台服务有硬限制：Termux 在后台、且没有正在运行的前台服务时，这一步会被
 * 系统拒绝，异常抛出后**结果 bundle 永远发不出来**，客户端只能看到一个超时。表现出来
 * 就是「配置全对、权限全有、命令就是不执行，但把 Termux 切到前台就好了」。
 *
 * 这个问题不在我们这边，也无法通过改 Intent 参数绕开。唯一的解法是**不再每次去启动
 * 服务**：在 Termux 里常驻一个普通进程，之后所有命令都通过它执行。常驻进程是一次性
 * 开销，不触发任何服务启动限制。
 *
 * ## 顺带拿到的能力
 *
 *  - 持久 shell 语义：环境变量、`cd`、`export` 在多次调用间保留（同一进程）；
 *  - 单条命令不受「服务启动 + 会话创建」的额外延迟；
 *  - 结果走普通 HTTP 响应，不依赖 PendingIntent 广播，不会「执行了但结果丢了」。
 *
 * ## 边界与代价
 *
 *  - 服务端脚本需要 python（Termux 不自带），首次要 `pkg install python`；
 *  - 只监听 `127.0.0.1`，不对外暴露；
 *  - 用随机 token 鉴权。token 存在 FurAgent 私有目录，启动命令里带一次，所以能读到
 *    Termux shell 历史的人可以拿到 —— 但那只限于本机已授权用户，且端口不对局域网开放。
 */
object TermuxHttp {

    /** 监听端口。固定值，方便 Termux:Boot 与自检命令共用。 */
    const val PORT = 8765

    private const val BASE = "http://127.0.0.1:$PORT"
    private const val TOKEN_FILE = "termux_http_token"
    private const val SERVER_PATH = "~/.furagent/server.py"
    private const val PID_PATH = "~/.furagent/server.pid"

    /** 服务端脚本版本。客户端与 /ping 返回值不一致时提示重装，避免协议漂移。 */
    private const val SERVER_VERSION = 4

    /** 连通性探测的负缓存时长，避免每个工具调用都白等一次连接超时。 */
    private const val PING_TTL_MS = 5_000L
    @Volatile private var lastPingOk = false
    @Volatile private var lastPingAt = 0L

    data class Exec(
        val code: Int,
        val stdout: String,
        val stderr: String,
        val error: String = "",
        val timedOut: Boolean = false,
    ) {
        val ok: Boolean get() = !timedOut && error.isBlank() && code == 0
    }

    // region token

    /**
     * 取（必要时生成）本次安装的访问 token。
     *
     * 存在应用私有目录，Termux 读不到 —— 所以它是由启动命令以环境变量形式传进去的。
     * 这是刻意的不对称：读权限只在 FurAgent 一侧，Termux 侧只需要「被给到」。
     */
    fun token(context: Context): String {
        val f = File(context.filesDir, TOKEN_FILE)
        try {
            if (f.exists()) {
                val s = f.readText().trim()
                if (s.length >= 24) return s
            }
        } catch (_: Exception) {
        }
        val fresh = buildString {
            repeat(4) { append(java.util.UUID.randomUUID().toString().replace("-", "")) }
        }
        try {
            f.writeText(fresh)
        } catch (e: Exception) {
            AgentLogger.log("ERR", "写入 Termux HTTP token 失败：${e.message}")
        }
        return fresh
    }

    // endregion

    // region 服务端脚本

    /**
     * Termux 侧要跑的 python 服务端。
     *
     * 刻意写得极简：只用标准库，不依赖 flask；`ThreadingHTTPServer` 保证一个长命令
     * 不会把后续请求堵死；超时由服务端自己用 `subprocess.run(timeout=)` 控制，
     * 这样即使客户端断开，进程也会被清理掉，不会留一堆僵尸。
     */
    fun serverScript(): String = """
import json, os, subprocess, sys, tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = $SERVER_VERSION
TOKEN = os.environ.get("FURAGENT_TOKEN", "")
PORT = int(os.environ.get("FURAGENT_PORT", "$PORT"))
PREFIX = os.environ.get("PREFIX", "/data/data/com.termux/files/usr")
BASH = os.path.join(PREFIX, "bin", "bash")
PYTHON = os.path.join(PREFIX, "bin", "python3")
HOME = os.path.expanduser("~")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/ping":
            self._json(200, {"ok": True, "version": VERSION, "pid": os.getpid(),
                             "prefix": PREFIX, "home": HOME})
        else:
            self._json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/exec":
            self._json(404, {"error": "not found"})
            return
        if TOKEN and self.headers.get("X-Furagent-Token") != TOKEN:
            self._json(403, {"error": "bad token"})
            return
        try:
            n = int(self.headers.get("Content-Length") or 0)
            req = json.loads(self.rfile.read(n) or b"{}")
        except Exception as e:
            self._json(400, {"error": "bad request: %s" % e})
            return

        # mode=sh 是默认且与旧客户端完全兼容；py/pyfile 让 AI 直接跑 Python，
        # 不必先把代码落盘再拼一条 bash 命令。代码写临时文件、finally 删除。
        mode = req.get("mode") or "sh"
        try:
            timeout = float(req.get("timeout") or 60)
        except Exception:
            timeout = 60.0
        cwd = req.get("cwd") or HOME
        if not os.path.isdir(cwd):
            cwd = HOME

        py = PYTHON if os.path.exists(PYTHON) else os.path.join(PREFIX, "bin", "python")
        if mode == "py":
            code = req.get("code") or ""
            if not code.strip():
                self._json(400, {"error": "empty code"})
                return
            try:
                fd, path = tempfile.mkstemp(prefix="furagent_run_", suffix=".py")
                with os.fdopen(fd, "w") as f:
                    f.write(code)
            except Exception as e:
                self._json(200, {"code": -1, "stdout": "", "stderr": "写临时脚本失败：%s" % e})
                return
            try:
                self._run([py, path], cwd, timeout)
            finally:
                try:
                    os.unlink(path)
                except OSError:
                    pass
            return
        if mode == "pyfile":
            path = req.get("path") or ""
            if not path or not os.path.isfile(path):
                self._json(400, {"error": "file not found: %s" % path})
                return
            self._run([py, path], cwd, timeout)
            return
        if mode != "sh":
            self._json(400, {"error": "unknown mode: %s" % mode})
            return

        cmd = req.get("cmd") or ""
        if not cmd:
            self._json(400, {"error": "empty cmd"})
            return
        shell = BASH if os.path.exists(BASH) else "/system/bin/sh"
        self._run([shell, "-lc", cmd], cwd, timeout)

    def _run(self, argv, cwd, timeout):
        try:
            p = subprocess.run(argv, cwd=cwd,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               timeout=timeout)
            self._json(200, {"code": p.returncode,
                             "stdout": p.stdout.decode("utf-8", "replace"),
                             "stderr": p.stderr.decode("utf-8", "replace")})
        except subprocess.TimeoutExpired as e:
            out = (e.stdout or b"").decode("utf-8", "replace")
            err = (e.stderr or b"").decode("utf-8", "replace")
            self._json(200, {"code": -1, "stdout": out, "timeout": True,
                             "stderr": (err + "\n" if err else "") + "命令超过 %ss 未结束，已终止。" % timeout})
        except Exception as e:
            self._json(200, {"code": -1, "stdout": "", "stderr": "执行失败：%s" % e})


def main():
    pidfile = os.path.join(HOME, ".furagent", "server.pid")
    try:
        os.makedirs(os.path.dirname(pidfile), exist_ok=True)
        with open(pidfile, "w") as f:
            f.write(str(os.getpid()))
    except Exception:
        pass
    srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    srv.daemon_threads = True
    sys.stderr.write("furagent server v%d on 127.0.0.1:%d\n" % (VERSION, PORT))
    sys.stderr.flush()
    srv.serve_forever()


if __name__ == "__main__":
    main()
""".trimIndent()

    /**
     * 在 Termux 里粘一次就能把服务端拉起来的命令。
     *
     * 设计要点：
     *  - 脚本用 base64 传，避免 python 里的引号/换行被 shell 吃掉；
     *  - 先 kill 旧进程（读 pidfile），否则端口占用会让新进程直接退出，而用户看到的
     *    只是「还是连不上」；
     *  - 最后自带一次 curl 自检，让用户当场知道成没成，不用回来问。
     */
    fun bootstrapCommand(context: Context): String {
        val b64 = Base64.encodeToString(serverScript().toByteArray(), Base64.NO_WRAP)
        val tk = token(context)
        return buildString {
            append("command -v python >/dev/null 2>&1 || pkg install -y python; ")
            append("mkdir -p ~/.furagent; ")
            append("echo '").append(b64).append("' | base64 -d > ").append(SERVER_PATH).append("; ")
            append("[ -f ").append(PID_PATH).append($$" ] && kill \"$(cat ").append(PID_PATH)
            append(")\" 2>/dev/null; sleep 0.3; ")
            append("FURAGENT_TOKEN='").append(tk).append("' nohup python ").append(SERVER_PATH)
            append(" >~/.furagent/server.log 2>&1 & ")
            append("sleep 1; ")
            append("echo '--- 自检 ---'; ")
            append("curl -s -m 3 ").append(BASE).append("/ping || ")
            append("(echo '端口没起来，日志：'; cat ~/.furagent/server.log)")
        }
    }

    /**
     * 供 Shizuku shell(uid 2000) 启动服务端的引导命令。
     *
     * 背景（2026-11-17 实测定案）：server 由 run-as 从 root/空 groups 继承，缺 inet(3003)，
     * 它 fork 的命令全部 DNS 失败；而 ADB Shizuku shell(uid 2000) **有完整 groups（含 3003）**，
     * 能解析域名。所以让 shell 起服务端，其 fork 的子进程就带 inet，DNS 正常。
     *
     * shell 读不到 Termux 私有目录，故把 server.py 放到 /sdcard 共享区（两边都能读），
     * python 仍用 Termux 的绝对路径（shell 可执行，实测已验证）。不引入 root。
     */
    fun shellBootstrapCommand(context: Context): String {
        val b64 = Base64.encodeToString(serverScript().toByteArray(), Base64.NO_WRAP)
        val tk = token(context)
        val sharedDir = "/sdcard/FurAgent/.termux"
        val sharedScript = "$sharedDir/server.py"
        val py = "${TermuxBridge.PREFIX}/bin/python"
        return buildString {
            append("mkdir -p $sharedDir; ")
            append("echo '").append(b64).append("' | base64 -d > ").append(sharedScript).append("; ")
            // 停掉可能存在的旧服务（读 Termux 侧 pidfile，shell 可读 /sdcard）
            append("[ -f $sharedDir/server.pid ] && kill \$(cat $sharedDir/server.pid) 2>/dev/null; ")
            append("FURAGENT_TOKEN='").append(tk).append("' PREFIX=").append(TermuxBridge.PREFIX).append(" nohup ").append(py)
            append(" ").append(sharedScript)
            append(" >$sharedDir/server.log 2>&1 & ")
            append("echo \$! > $sharedDir/server.pid; ")
            append("sleep 1; ")
            append("curl -s -m 3 ").append(BASE).append("/ping || (echo '未起来，日志：'; cat $sharedDir/server.log)")
        }
    }

    // endregion

    // region 客户端

    /**
     * 服务端是否在线。
     *
     * 负结果缓存 5 秒：`run()` 每次都会问一次，没有缓存的话在服务端没起的情况下
     * 每条命令都要白等一个连接超时。
     */
    suspend fun available(context: Context, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastPingAt < PING_TTL_MS) return lastPingOk
        val ok = ping(context)
        lastPingOk = ok
        lastPingAt = now
        return ok
    }

    /** 清掉连通性缓存（用户刚点过「启动服务端」时调）。 */
    fun invalidate() {
        lastPingOk = false
        lastPingAt = 0L
    }

    private suspend fun ping(context: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val conn = (URL("$BASE/ping").openConnection() as HttpURLConnection).apply {
                connectTimeout = 600
                readTimeout = 1_200
                requestMethod = "GET"
            }
            try {
                if (conn.responseCode != 200) return@withContext false
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = JSONObject(text)
                if (!obj.optBoolean("ok", false)) return@withContext false
                val ver = obj.optInt("version", 0)
                if (ver != SERVER_VERSION) {
                    AgentLogger.log(
                        "SHELL",
                        "Termux HTTP 服务端版本 $ver 与客户端 $SERVER_VERSION 不一致，建议重新执行启动命令"
                    )
                }
                true
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun exec(
        context: Context,
        command: String,
        timeoutMs: Long,
        cwd: String? = null,
    ): Exec = withContext(Dispatchers.IO) {
        execRequest(context, JSONObject().apply {
            put("mode", "sh")
            put("cmd", command)
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
        }.toString(), timeoutMs)
    }

    /**
     * 直接执行一段 Python 代码（服务端写临时文件后运行）。
     * 相比让 AI 先用 heredoc 把代码落盘再 bash 执行，省一轮且避免引号转义踩坑。
     */
    suspend fun runCode(
        context: Context,
        code: String,
        timeoutMs: Long,
        cwd: String? = null,
    ): Exec = withContext(Dispatchers.IO) {
        execRequest(context, JSONObject().apply {
            put("mode", "py")
            put("code", code)
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
        }.toString(), timeoutMs)
    }

    /** 执行 Termux 里已存在的一个 .py 文件。 */
    suspend fun runPyFile(
        context: Context,
        path: String,
        timeoutMs: Long,
        cwd: String? = null,
    ): Exec = withContext(Dispatchers.IO) {
        execRequest(context, JSONObject().apply {
            put("mode", "pyfile")
            put("path", path)
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
        }.toString(), timeoutMs)
    }

    /** 三种 mode 共用的 POST /exec 实现。 */
    private suspend fun execRequest(context: Context, payload: String, timeoutMs: Long): Exec {
        // 服务端按秒计时，向上取整并多给 2 秒，避免「服务端刚好超时、客户端先断」的竞态。
        val body = JSONObject(payload).apply {
            put("timeout", (timeoutMs / 1000.0).let { ceil(it) } + 2.0)
        }.toString()

        return try {
            val conn = (withContext(Dispatchers.IO) {
                URL("$BASE/exec").openConnection()
            } as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3_000
                // 客户端比服务端多等 5 秒：让服务端有机会把它自己的超时结果写回来，
                // 否则客户端先断，就分不清「命令超时」和「网络断了」。
                readTimeout = (timeoutMs + 5_000L).toInt()
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-Furagent-Token", token(context))
            }
            try {
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 403) {
                    return Exec(
                        -2, "", "",
                        "本地 HTTP 服务端拒绝了请求（token 不匹配）。服务端可能是旧配置启动的，" +
                                "重新执行一次「启动服务端」命令即可。"
                    )
                }
                if (code !in 200..299) {
                    return Exec(-1, "", "", "本地 HTTP 服务端返回 $code：${text.take(300)}")
                }
                val obj = JSONObject(text)
                Exec(
                    code = obj.optInt("code", -1),
                    stdout = obj.optString("stdout", ""),
                    stderr = obj.optString("stderr", ""),
                    error = obj.optString("error", ""),
                    timedOut = obj.optBoolean("timeout", false),
                )
            } finally {
                conn.disconnect()
            }
        } catch (e: java.net.SocketTimeoutException) {
            Exec(
                -1, "", "",
                "本地 HTTP 请求超时（${timeoutMs}ms）。命令可能仍在 Termux 里跑，也可能服务端卡住了。",
                timedOut = true,
            )
        } catch (e: Exception) {
            invalidate()
            Exec(-1, "", "", "连接本地 HTTP 服务端失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    // endregion
}
