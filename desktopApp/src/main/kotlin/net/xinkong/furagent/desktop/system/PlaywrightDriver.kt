package net.xinkong.furagent.desktop.system

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.data.DesktopPaths
import net.xinkong.furagent.desktop.tools.PythonTools
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Python Playwright 驱动（仅桌面端）。
 *
 * 浏览器会话常驻：第一条动作带 headed/channel/user_data_dir/cdp/state 初始化一次，
 * 之后所有动作复用同一个 page，直到 op=close。有头窗口不会在动作结束后消失，
 * 真人过验证 / 登录后 bot 可在同一页面继续，并把登录态存成具名 state 文件复用。
 *
 * 登录态两层：
 *  - state 文件（storage_state JSON，cookies + localStorage）：默认 default，close 时自动保存，
 *    下次启动自动加载；支持导入 Netscape cookies.txt / Playwright JSON、导出、多具名 profile。
 *  - user_data_dir（persistent context）：完整浏览器 profile，含 IndexedDB/service worker。
 *
 * 复用内置 Python（playwright 包随构建分发）；浏览器一律用系统已装的 Edge/Chrome，
 * FurAgent 不分发也不下载浏览器本体。
 * 协议文本（错误、说明）一律英文，AI 可见。
 */
object PlaywrightDriver {

    fun baseDir(): File = File(DesktopPaths.dataDir(), "playwright").apply { mkdirs() }

    fun statesDir(): File = File(baseDir(), "states").apply { mkdirs() }

    /** 内置浏览器扩展的释放目录。 */
    fun extensionDir(): File = File(baseDir(), "extension").apply { mkdirs() }

    private val EXTENSION_FILES = listOf(
        "manifest.json", "background.js", "connect.html", "connect.js",
        "manage.html", "manage.js", "README.md", "LICENSE-APACHE-2.0.txt",
        "icons/icon-16.png", "icons/icon-32.png", "icons/icon-48.png", "icons/icon-128.png"
    )

    /**
     * 把随应用打包的扩展释放到数据目录并校验完整性。
     * 资源内容变化时自动覆盖，用户在浏览器里加载一次后即可长期复用。
     */
    fun ensureExtension(): File {
        val dir = extensionDir()
        val missing = mutableListOf<String>()
        for (rel in EXTENSION_FILES) {
            val resource = "furagent-extension/$rel"
            val stream = javaClass.classLoader.getResourceAsStream(resource)
                ?: Thread.currentThread().contextClassLoader.getResourceAsStream(resource)
            if (stream == null) {
                missing += rel
                continue
            }
            val bytes = stream.use { it.readBytes() }
            val out = File(dir, rel)
            if (!out.isFile || !out.readBytes().contentEquals(bytes)) {
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Bundled browser extension is incomplete: ${missing.joinToString(", ")}")
        }
        return dir
    }

    /** state 名只允许安全字符，防止路径穿越。 */
    fun sanitizeStateName(name: String): String {
        val n = name.trim().ifBlank { "default" }
        val cleaned = n.replace(Regex("[^A-Za-z0-9_.-]"), "_").trim('.')
        return cleaned.ifBlank { "default" }
    }

    fun stateFile(name: String): File = File(statesDir(), sanitizeStateName(name) + ".json")

    fun listStates(): List<String> =
        statesDir().listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) }
            ?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()

    private fun scriptFile(): File = File(baseDir(), "browser.py")

    /** 首次调用写出脚本；内容变化则覆盖（版本升级用）。 */
    fun ensureScript(): File {
        val f = scriptFile()
        val content = BROWSER_PY.trimIndent() + "\n"
        if (!f.isFile || f.readText(Charsets.UTF_8) != content) {
            f.writeText(content, Charsets.UTF_8)
        }
        return f
    }

    fun python(): String? = PythonTools.getPythonPath()

    /** 这台机器上已经装好的浏览器：有它就完全不需要下载 Chromium。 */
    data class SystemBrowser(val channel: String, val label: String, val path: String)

    fun systemBrowser(): SystemBrowser? {
        val os = System.getProperty("os.name").orEmpty()
        val isWin = os.contains("win", true)
        val isMac = os.contains("mac", true)
        val found = mutableListOf<SystemBrowser>()
        if (isWin) {
            val pf = System.getenv("ProgramFiles").orEmpty()
            val pf86 = System.getenv("ProgramFiles(x86)").orEmpty()
            val local = System.getenv("LOCALAPPDATA").orEmpty()
            listOf(pf86, pf).forEach { if (it.isNotBlank()) found += SystemBrowser("msedge", "Microsoft Edge", "$it\\Microsoft\\Edge\\Application\\msedge.exe") }
            listOf(pf, pf86, local).forEach { if (it.isNotBlank()) found += SystemBrowser("chrome", "Google Chrome", "$it\\Google\\Chrome\\Application\\chrome.exe") }
        } else if (isMac) {
            found += SystemBrowser("msedge", "Microsoft Edge", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")
            found += SystemBrowser("chrome", "Google Chrome", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
        } else {
            found += SystemBrowser("msedge", "Microsoft Edge", "/usr/bin/microsoft-edge")
            found += SystemBrowser("chrome", "Google Chrome", "/usr/bin/google-chrome")
        }
        return found.firstOrNull { File(it.path).isFile }
    }

    fun playwrightInstalled(): Boolean {
        val py = python() ?: return false
        return try {
            val pb = ProcessBuilder(py, "-c", "import playwright; print(playwright.__file__)")
            environment(pb)
            val p = pb.start()
            val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 && out.isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    /** 注入隔离环境：UTF-8 + 内置 Python 的包目录。 */
    fun environment(pb: ProcessBuilder) {
        val env = pb.environment()
        if (env["PYTHONIOENCODING"].isNullOrBlank()) env["PYTHONIOENCODING"] = "utf-8"
        if (env["PYTHONUTF8"].isNullOrBlank()) env["PYTHONUTF8"] = "1"
        BundledPython.environment().forEach { (k, v) ->
            if (env[k].isNullOrBlank()) env[k] = v
        }
    }

    private class Session(
        val process: Process,
        val writer: BufferedWriter,
        val responses: LinkedBlockingQueue<String>,
        val statePath: String
    ) {
        @Volatile
        var alive: Boolean = true
    }

    @Volatile
    private var session: Session? = null

    /** 串行化所有动作，避免两个协程同时写 stdin 造成响应错配。 */
    private val lock = Mutex()

    /** Keep the latest stderr lines so failures can report the real cause. */
    private val errLog = ConcurrentLinkedQueue<String>()

    fun hasSession(): Boolean = session?.alive == true

    init {
        Runtime.getRuntime().addShutdownHook(Thread { closeSessionQuiet() })
    }

    /**
     * 执行一个浏览器动作。第一条动作会隐式 init 常驻会话；op=close 显式关闭。
     * state_import/state_export 只操作文件，不启动浏览器。
     */
    suspend fun run(actionJson: String, timeoutSec: Int = 120): ToolResult = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val req = runCatching { JSONObject(actionJson) }.getOrNull()
                    ?: return@withLock ToolResult.fail("Invalid browser action JSON.")
                val op = req.optString("op", "").trim().lowercase()
                req.put("op", op)
                if (op == "close") return@withLock closeSession()
                normalizeStatePaths(op, req)
                val fileOnly = op == "state_import" || op == "state_export"
                val startedNew = session?.alive != true
                if (startedNew) {
                    session = startSession(req, timeoutSec, deferBrowser = fileOnly)
                }
                val current = session
                    ?: return@withLock ToolResult.fail("Browser session is not available.")
                val result = exchange(current, req.toString(), timeoutSec, closeOnFailure = true)
                // 只在为纯文件操作临时新建会话时关闭；不能误关用户正在使用的会话。
                if (fileOnly && startedNew) closeSession()
                result
            } catch (e: Exception) {
                ToolResult.fail("Browser driver error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** 显式关闭当前会话；关闭前由脚本自动把登录态写回 state 文件。 */
    fun closeSession(): ToolResult {
        val s = session ?: return ToolResult.ok("No active browser session.")
        session = null
        s.alive = false
        val shutdown = JSONObject().put("op", "__shutdown").put("state", s.statePath).toString()
        val shutdownResult = runCatching { exchange(s, shutdown, 20, closeOnFailure = false) }.getOrNull()
        try {
            if (!s.process.waitFor(3, TimeUnit.SECONDS)) s.process.destroyForcibly()
        } catch (_: Exception) {
            s.process.destroyForcibly()
        }
        // 登录态写回失败要告诉用户，否则误以为下次仍保持登录。
        val warning = shutdownResult?.takeIf { !it.success }?.let { " (login state save failed: ${it.output.take(200)})" }.orEmpty()
        return ToolResult.ok("Browser session closed.$warning")
    }

    private fun closeSessionQuiet() {
        try {
            closeSession()
        } catch (_: Exception) {
        }
    }

    /**
     * state_* 的 name 参数统一解析成 statesDir 下的绝对路径，
     * 否则 Python 进程会写到自己的工作目录，和加载路径对不上。
     */
    private fun normalizeStatePaths(op: String, req: JSONObject) {
        fun resolveName(key: String) {
            val v = req.optString(key, "")
            if (v.isBlank()) return
            // 已经是绝对路径（用户明确指定文件）就不动
            if (v.startsWith("/") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(v)) return
            req.put(key, stateFile(v).absolutePath)
        }
        when (op) {
            "state_save" -> {
                when {
                    req.has("save_to") -> resolveName("save_to")
                    req.optString("state", "").isNotBlank() -> {
                        resolveName("state")
                        req.put("save_to", req.optString("state"))
                    }
                    // 都没给：不注入 save_to，让脚本回退到会话自身的 STATE_PATH。
                }
            }
            "state_import" -> resolveName("save_to")
            "state_export" -> resolveName("state")
        }
    }

    private fun startSession(first: JSONObject, timeoutSec: Int, deferBrowser: Boolean): Session {
        val py = python()
            ?: throw IllegalStateException("Python 3 is required for the browser tool but was not found.")
        if (!deferBrowser && !playwrightInstalled()) {
            throw IllegalStateException(
                "The Playwright Python package is missing. It ships with packaged FurAgent builds; in a dev " +
                    "checkout run: python -m pip install playwright. FurAgent drives the installed Chrome or " +
                    "Edge and never downloads a browser."
            )
        }
        val requestedChannel = first.optString("channel", "").trim().lowercase().let {
            if (it == "edge") "msedge" else it
        }
        // 只用系统已装的 Edge/Chrome：FurAgent 不下载任何浏览器。
        val resolvedChannel = requestedChannel.ifBlank { systemBrowser()?.channel.orEmpty() }
        if (!deferBrowser && resolvedChannel.isBlank()) {
            throw IllegalStateException(
                "No Chrome or Edge found on this machine. Install Microsoft Edge or Google Chrome and retry; " +
                    "FurAgent drives the installed browser instead of downloading one."
            )
        }
        val script = ensureScript()
        val pb = ProcessBuilder(py, script.absolutePath)
        environment(pb)
        pb.redirectErrorStream(false)
        val p = pb.start()

        val responses = LinkedBlockingQueue<String>()
        val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
        Thread {
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    responses.offer(line)
                }
            } catch (_: Exception) {
            }
            // 进程退出即刻标记会话失效，下一次调用走重建分支，避免僵尸会话等满超时。
            session?.alive = false
            responses.offer("""{"ok":false,"error":"browser process exited"}""")
        }.apply { isDaemon = true; name = "playwright-stdout"; start() }

        Thread {
            try {
                BufferedReader(InputStreamReader(p.errorStream, Charsets.UTF_8)).useLines { lines ->
                    lines.forEach { line ->
                        errLog.offer(line.take(400))
                        while (errLog.size > 40) errLog.poll()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; name = "playwright-stderr"; start() }

        val w = p.outputStream.bufferedWriter(Charsets.UTF_8)
        val statePath = stateFile(first.optString("state", "default")).absolutePath
        val s = Session(p, w, responses, statePath)
        if (requestedChannel.isBlank() && resolvedChannel.isNotBlank()) {
            DesktopLogger.info("Playwright", "使用系统浏览器：$resolvedChannel")
        }
        val init = JSONObject()
            .put("op", "__init")
            .put("headed", first.optBoolean("headed", false))
            .put("channel", resolvedChannel)
            .put("user_data_dir", first.optString("user_data_dir", ""))
            .put("cdp", first.optString("cdp", ""))
            .put("state", statePath)
            .put("defer_browser", deferBrowser)
        val res = exchange(s, init.toString(), timeoutSec, closeOnFailure = false)
        val ok = res.success
        if (!ok) {
            s.alive = false
            p.destroyForcibly()
            val reason = res.output.ifBlank { errLog.toList().takeLast(5).joinToString(" | ") }
            throw IllegalStateException(explainLaunchFailure(reason))
        }
        return s
    }

    /** 缺 Chromium 的原始报错很长很吓人，翻译成一句能照做的话。 */
    private fun explainLaunchFailure(reason: String): String {
        if (!reason.contains("Executable doesn't exist", true)) {
            return "Browser init failed: ${reason.take(400)}"
        }
        val sys = systemBrowser()
        return if (sys != null) {
            "Browser init failed: Playwright could not start ${sys.label} at ${sys.path}. " +
                "Confirm the browser opens by hand, then retry with channel=${sys.channel}."
        } else {
            "Browser init failed: no Chrome or Edge was found. Install one of them and retry."
        }
    }

    /** 发一条命令并等一行响应；失败/超时时按 closeOnFailure 决定是否结束会话。 */
    private fun exchange(s: Session, json: String, timeoutSec: Int, closeOnFailure: Boolean): ToolResult {
        try {
            synchronized(s.writer) {
                s.writer.write(json.replace("\n", " "))
                s.writer.newLine()
                s.writer.flush()
            }
        } catch (e: Exception) {
            if (closeOnFailure) closeSession()
            return ToolResult.fail("Browser session write failed: ${e.message ?: e.javaClass.simpleName}")
        }
        val raw = s.responses.poll(timeoutSec.toLong(), TimeUnit.SECONDS)
        if (raw == null) {
            if (closeOnFailure) closeSession()
            return ToolResult.fail("Browser action timed out after ${timeoutSec}s.")
        }
        val resp = runCatching { JSONObject(raw) }.getOrNull()
            ?: run {
                if (closeOnFailure) closeSession()
                return ToolResult.fail("Browser returned an invalid response: ${raw.take(400)}")
            }
        return if (resp.optBoolean("ok")) {
            ToolResult.ok(resp.optString("text").take(20_000))
        } else {
            ToolResult.fail(resp.optString("error").ifBlank { raw }.take(2_000))
        }
    }

    /** 内嵌脚本：常驻进程，逐行读 JSON 动作，逐行回 JSON 结果。 */
    private val BROWSER_PY = """
import sys, json, os, time

PW = None
BROWSER = None
CONTEXT = None
PAGE = None
STATE_PATH = ""
CDP_MODE = False
OWN_CONTEXT = True

def emit(ok, text="", error=""):
    sys.stdout.write(json.dumps({"ok": bool(ok), "text": text or "", "error": error or ""}, ensure_ascii=False) + "\n")
    sys.stdout.flush()

def find(a):
    role = (a.get("role") or "").strip()
    name = (a.get("name") or "").strip()
    label = (a.get("label") or "").strip()
    text = (a.get("text") or "").strip()
    sel = (a.get("selector") or "").strip()
    if role:
        return PAGE.get_by_role(role, name=name) if name else PAGE.get_by_role(role)
    if label:
        return PAGE.get_by_label(label)
    if text:
        return PAGE.get_by_text(text)
    if sel:
        return PAGE.locator(sel)
    return None

def read_many_pages(a):
    # Read every open tab in one call, each with its URL. view=text|interactive.
    view = a.get("view", "text")
    limit = int(a.get("max_chars_per_tab", 4000))
    parts = []
    for i, p in enumerate(CONTEXT.pages):
        try:
            url = p.url or ""
            if url in ("about:blank", ""):
                continue
            if view == "interactive":
                sels = "a[href],button,input,select,textarea,[role=button],[role=link],[contenteditable=true],summary"
                lines = []
                for e in p.query_selector_all(sels):
                    try:
                        label = (e.inner_text() or "").strip() or e.get_attribute("aria-label") or e.get_attribute("placeholder") or ""
                        if label:
                            lines.append(label)
                    except Exception:
                        pass
                body = "\n".join(lines)
            else:
                raw = p.locator("body").inner_text() if p.query_selector("body") else ""
                body = "\n".join(x.strip() for x in raw.splitlines() if x.strip())
            if body:
                parts.append("[tab %d] %s\n%s" % (i, url, body[:limit]))
        except Exception:
            pass
    emit(True, text=("\n\n".join(parts) if parts else "(no readable open tabs)"))

def dump_page(a, navigate):
    if navigate:
        url = (a.get("url") or "").strip()
        if not url:
            emit(False, error="missing url")
            return
        PAGE.goto(url, timeout=int(a.get("timeout_sec", 30)) * 1000, wait_until=a.get("wait_until", "load"))
    dump = a.get("dump", "text")
    view = a.get("view", "")
    if dump == "title":
        out = PAGE.title() or ""
    elif dump == "html":
        out = PAGE.content()
    elif dump == "links":
        out = "\n".join((e.get_attribute("href") or "") + "\t" + (e.inner_text() or "") for e in PAGE.query_selector_all("a[href]"))
    elif view == "full":
        out = PAGE.content()
    elif view == "interactive":
        # Only actionable elements and their label text — the web equivalent of
        # mobile ui interactive mode. Far cheaper than a full page dump.
        sels = "a[href],button,input,select,textarea,[role=button],[role=link],[contenteditable=true],summary"
        parts = []
        for e in PAGE.query_selector_all(sels):
            try:
                label = (e.inner_text() or "").strip() or e.get_attribute("aria-label") or e.get_attribute("placeholder") or e.get_attribute("value") or ""
                tag = e.evaluate("el => el.tagName.toLowerCase()")
                typ = e.get_attribute("type") or ""
                href = e.get_attribute("href") or ""
                line = "[" + tag + (" type=" + typ if typ else "") + "] " + label.strip()
                if href:
                    line += " -> " + href
                if line.strip():
                    parts.append(line)
            except Exception:
                pass
        out = "\n".join(parts)
    else:
        # view=text (default): visible text with whitespace collapsed.
        raw = PAGE.locator("body").inner_text() if PAGE.query_selector("body") else PAGE.content()
        out = "\n".join(line.strip() for line in raw.splitlines() if line.strip())
    ev = (a.get("eval") or "").strip()
    if ev:
        out += "\n[eval] " + json.dumps(PAGE.evaluate(ev), ensure_ascii=False)
    emit(True, text=out)

def write_state(path, state):
    d = os.path.dirname(path)
    if d:
        os.makedirs(d, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)

def save_state(path):
    if not path or CONTEXT is None:
        return "no active context or state path"
    try:
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        CONTEXT.storage_state(path=path)
        return ""
    except Exception as e:
        return str(e)

def parse_netscape(text):
    cookies = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        httponly = False
        if line.startswith("#HttpOnly_"):
            httponly = True
            line = line[len("#HttpOnly_"):]
        if line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 7:
            continue
        domain, flag, path, secure, expires, name, value = parts[:7]
        try:
            exp = float(expires)
        except Exception:
            exp = -1.0
        if exp <= 0:
            exp = -1.0
        cookies.append({
            "name": name,
            "value": value,
            "domain": domain,
            "path": path or "/",
            "secure": secure.strip().upper() == "TRUE",
            "httpOnly": httponly,
            "expires": exp,
        })
    return cookies

def do_state_import(a):
    src = (a.get("path") or "").strip()
    target = (a.get("save_to") or a.get("state") or "").strip()
    if not src or not os.path.isfile(src):
        emit(False, error="source file not found")
        return
    if not target:
        emit(False, error="missing save_to state path")
        return
    try:
        with open(src, "r", encoding="utf-8", errors="ignore") as f:
            data = f.read()
        state = {"cookies": [], "origins": []}
        if data.lstrip().startswith("{"):
            parsed = json.loads(data)
            state["cookies"] = parsed.get("cookies", [])
            state["origins"] = parsed.get("origins", [])
        else:
            state["cookies"] = parse_netscape(data)
        now = time.time()
        kept = []
        for c in state["cookies"]:
            try:
                exp = float(c.get("expires", -1))
            except Exception:
                exp = -1.0
            if exp < 0 or exp > now:
                kept.append(c)
        state["cookies"] = kept
        write_state(target, state)
        if CONTEXT is not None and kept:
            try:
                CONTEXT.add_cookies(kept)
            except Exception:
                pass
        emit(True, text="Imported %d cookies into %s" % (len(kept), target))
    except Exception as e:
        emit(False, error=type(e).__name__ + ": " + str(e))

def do_state_export(a):
    src = (a.get("state") or a.get("path") or "").strip()
    if not src or not os.path.isfile(src):
        emit(False, error="state file not found")
        return
    fmt = (a.get("format") or "json").lower()
    try:
        with open(src, "r", encoding="utf-8") as f:
            st = json.load(f)
        if fmt == "cookies.txt":
            lines = ["# Netscape HTTP Cookie File"]
            for c in st.get("cookies", []):
                domain = c.get("domain", "")
                flag = "TRUE" if domain.startswith(".") else "FALSE"
                exp = c.get("expires", -1)
                try:
                    exp_s = "0" if float(exp) < 0 else str(int(float(exp)))
                except Exception:
                    exp_s = "0"
                lines.append("\t".join([
                    domain, flag, c.get("path", "/"),
                    "TRUE" if c.get("secure") else "FALSE",
                    exp_s, c.get("name", ""), c.get("value", "")
                ]))
            out = "\n".join(lines)
        else:
            out = json.dumps(st, ensure_ascii=False, indent=2)
        emit(True, text=out)
    except Exception as e:
        emit(False, error=type(e).__name__ + ": " + str(e))

def do_init(a):
    global PW, BROWSER, CONTEXT, PAGE, STATE_PATH, CDP_MODE, OWN_CONTEXT
    STATE_PATH = (a.get("state") or "").strip()
    if a.get("defer_browser"):
        emit(True, text="File-only driver ready")
        return
    from playwright.sync_api import sync_playwright
    PW = sync_playwright().start()
    cdp = (a.get("cdp") or "").strip()
    channel = (a.get("channel") or "").strip()
    udd = (a.get("user_data_dir") or "").strip()
    headless = not bool(a.get("headed", False))
    if cdp:
        CDP_MODE = True
        OWN_CONTEXT = False
        BROWSER = PW.chromium.connect_over_cdp(cdp)
        CONTEXT = BROWSER.contexts[0] if BROWSER.contexts else BROWSER.new_context()
    else:
        if udd:
            launch = {"headless": headless}
            if channel:
                launch["channel"] = channel
            CONTEXT = PW.chromium.launch_persistent_context(udd, **launch)
        else:
            launch = {"headless": headless}
            if channel:
                launch["channel"] = channel
            BROWSER = PW.chromium.launch(**launch)
            kwargs = {}
            if STATE_PATH and os.path.isfile(STATE_PATH):
                kwargs["storage_state"] = STATE_PATH
            CONTEXT = BROWSER.new_context(**kwargs)
    PAGE = CONTEXT.pages[0] if CONTEXT.pages else CONTEXT.new_page()
    # No dialog listener: Playwright auto-dismisses dialogs, so a stray alert()
    # never hangs the page waiting for a handler that never accepts it.
    emit(True, text="Browser ready. headless=%s channel=%s profile=%s cdp=%s state=%s" % (
        headless, channel or "bundled-chromium", udd or "none", cdp or "none",
        STATE_PATH if os.path.isfile(STATE_PATH) else "new"))

def do_shutdown(a):
    global PW, BROWSER, CONTEXT, PAGE
    state = (a.get("state") or STATE_PATH or "").strip()
    if state and CONTEXT is not None:
        err = save_state(state)
        if err:
            emit(False, error="state save failed: " + err)
    if not CDP_MODE:
        if OWN_CONTEXT and CONTEXT is not None:
            try:
                CONTEXT.close()
            except Exception:
                pass
        if BROWSER is not None:
            try:
                BROWSER.close()
            except Exception:
                pass
    if PW is not None:
        try:
            PW.stop()
        except Exception:
            pass
    CONTEXT = None
    BROWSER = None
    PAGE = None
    PW = None
    emit(True, text="Browser session closed")

def handle(a):
    global PAGE
    op = a.get("op", "")
    if op == "__init":
        do_init(a)
        return
    if op == "__shutdown":
        do_shutdown(a)
        return
    if op == "state_import":
        do_state_import(a)
        return
    if op == "state_export":
        do_state_export(a)
        return
    if op == "read_many":
        read_many_pages(a)
        return
    if PAGE is None:
        emit(False, error="Browser session is not initialized")
        return
    t = int(a.get("timeout_sec", 30)) * 1000
    if op in ("navigate", "read"):
        dump_page(a, navigate=(op != "read"))
    elif op == "snapshot":
        mode = (a.get("mode") or "").strip()
        try:
            snap = PAGE.aria_snapshot(mode=mode) if mode else PAGE.aria_snapshot()
        except TypeError:
            snap = PAGE.aria_snapshot()
        except Exception:
            try:
                snap = PAGE.locator("body").aria_snapshot()
            except Exception:
                snap = PAGE.locator("body").inner_text()
        emit(True, text="URL: " + PAGE.url + "\nTitle: " + (PAGE.title() or "") + "\n" + snap)
    elif op == "state_save":
        target = (a.get("save_to") or a.get("state") or STATE_PATH or "").strip()
        err = save_state(target)
        if err:
            emit(False, error=err)
        else:
            emit(True, text="Login state saved to " + target)
    elif op == "click":
        loc = find(a)
        if loc is None:
            emit(False, error="missing selector/role/label/text")
            return
        loc.click(
            timeout=t,
            button=a.get("button", "left"),
            click_count=max(1, int(a.get("count", 1))),
            force=bool(a.get("force", False)),
        )
        emit(True, text="Clicked element")
    elif op == "fill":
        loc = find(a)
        if loc is None:
            emit(False, error="missing selector/role/label/text")
            return
        loc.fill(a.get("value", ""), timeout=t)
        emit(True, text="Filled element")
    elif op == "type":
        loc = find(a)
        if loc is None:
            emit(False, error="missing selector/role/label/text")
            return
        text = a.get("text", a.get("value", ""))
        delay = max(0, int(a.get("delay_ms", 0)))
        try:
            loc.press_sequentially(text, delay=delay, timeout=t)
        except AttributeError:
            loc.type(text, delay=delay, timeout=t)
        emit(True, text="Typed text")
    elif op == "press":
        loc = find(a)
        if loc is not None and hasattr(loc, "press"):
            loc.press(a.get("key", "Enter"), timeout=t)
        else:
            PAGE.keyboard.press(a.get("key", "Enter"))
        emit(True, text="Pressed key")
    elif op == "select":
        loc = find(a)
        if loc is None:
            emit(False, error="missing selector/role/label/text")
            return
        val = a.get("value", "")
        try:
            loc.select_option(label=val, timeout=t)
        except Exception:
            loc.select_option(value=val, timeout=t)
        emit(True, text="Selected option")
    elif op == "screenshot":
        path = (a.get("path") or "").strip()
        if not path:
            emit(False, error="missing path")
            return
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        sel = (a.get("selector") or "").strip()
        if sel:
            PAGE.locator(sel).screenshot(path=path, timeout=t)
        else:
            PAGE.screenshot(path=path, full_page=bool(a.get("full_page", False)), timeout=t)
        emit(True, text="Screenshot saved to " + path)
    elif op == "eval":
        code = a.get("code", "")
        if not code:
            emit(False, error="missing code")
            return
        emit(True, text=json.dumps(PAGE.evaluate(code), ensure_ascii=False))
    elif op == "wait_for":
        txt = (a.get("text") or "").strip()
        sel = (a.get("selector") or "").strip()
        url_glob = (a.get("url") or "").strip()
        ms = max(0, int(a.get("ms", 0)))
        state = a.get("state", "visible")
        try:
            if ms > 0:
                PAGE.wait_for_timeout(ms)
                emit(True, text="Waited %d ms" % ms)
                return
            if txt:
                PAGE.get_by_text(txt).wait_for(state=state, timeout=t)
            elif sel:
                PAGE.locator(sel).wait_for(state=state, timeout=t)
            elif url_glob:
                PAGE.wait_for_url(url_glob, timeout=t, wait_until=a.get("wait_until", "load"))
            else:
                emit(False, error="wait_for needs text, selector, url or ms")
                return
            emit(True, text="Condition met: " + (txt or sel or url_glob))
        except Exception as e:
            emit(False, error="wait_for timeout: " + str(e)[:300])
    elif op == "back":
        PAGE.go_back(timeout=t, wait_until=a.get("wait_until", "load"))
        emit(True, text="Back to " + PAGE.url)
    elif op == "tabs":
        action = a.get("action", "list")
        if action == "list":
            lines = ["[%d] %s | %s" % (i, p.url, p.title() or "") for i, p in enumerate(CONTEXT.pages)]
            emit(True, text="Tabs:\n" + "\n".join(lines))
        elif action == "new":
            np = CONTEXT.new_page()
            u = (a.get("url") or "").strip()
            if u:
                np.goto(u, timeout=t, wait_until=a.get("wait_until", "load"))
            emit(True, text="New tab: " + np.url)
        elif action == "select":
            idx = int(a.get("index", 0))
            if idx < 0 or idx >= len(CONTEXT.pages):
                emit(False, error="tab index out of range")
                return
            PAGE = CONTEXT.pages[idx]
            PAGE.bring_to_front()
            emit(True, text="Selected tab %d: %s" % (idx, PAGE.url))
        elif action == "close":
            idx = int(a.get("index", 0))
            if idx < 0 or idx >= len(CONTEXT.pages):
                emit(False, error="tab index out of range")
                return
            CONTEXT.pages[idx].close()
            emit(True, text="Closed tab %d" % idx)
        else:
            emit(False, error="unknown tabs action: " + action)
    elif op == "pdf":
        path = (a.get("path") or "").strip()
        if not path:
            emit(False, error="missing path")
            return
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        PAGE.pdf(path=path, format=a.get("paper", "A4"), print_background=True,
                 landscape=bool(a.get("landscape", False)),
                 scale=float(a.get("scale", 1)))
        emit(True, text="PDF saved to " + path)
    elif op == "hover":
        loc = find(a)
        if loc is None:
            emit(False, error="missing selector/role/label/text")
            return
        loc.hover(timeout=t)
        emit(True, text="Hovered element")
    elif op == "upload":
        sel = (a.get("selector") or "").strip()
        files = a.get("paths") or []
        if not sel or not files:
            emit(False, error="upload needs selector and paths")
            return
        PAGE.locator(sel).set_input_files(files, timeout=t)
        emit(True, text="Uploaded %d file(s)" % len(files))
    elif op == "cookie":
        action = a.get("action", "list")
        if action == "list":
            emit(True, text=json.dumps(CONTEXT.cookies(), ensure_ascii=False, indent=2))
        elif action == "set":
            CONTEXT.add_cookies([{
                "name": a.get("name", ""), "value": a.get("value", ""),
                "domain": a.get("domain", ""), "path": a.get("path", "/"),
            }])
            emit(True, text="Cookie set")
        elif action == "delete":
            CONTEXT.clear_cookies(name=a.get("name", ""), domain=a.get("domain", ""))
            emit(True, text="Cookies deleted")
        elif action == "clear":
            CONTEXT.clear_cookies()
            emit(True, text="Cookies cleared")
        else:
            emit(False, error="unknown cookie action: " + action)
    elif op == "scroll":
        sel = (a.get("selector") or "").strip()
        dx = int(a.get("dx", 0))
        dy = int(a.get("dy", 0))
        if sel:
            loc = PAGE.locator(sel)
            if dy:
                loc.evaluate("(e, d) => e.scrollBy(0, d)", dy)
            if dx:
                loc.evaluate("(e, d) => e.scrollBy(d, 0)", dx)
            emit(True, text="Scrolled element")
        else:
            PAGE.evaluate("([x, y]) => window.scrollBy(x, y)", [dx, dy])
            emit(True, text="Scrolled page")
    elif op == "resize":
        w = max(200, int(a.get("width", 1280)))
        h = max(200, int(a.get("height", 800)))
        PAGE.set_viewport_size({"width": w, "height": h})
        emit(True, text="Viewport %dx%d" % (w, h))
    elif op == "storage":
        kind = "localStorage" if (a.get("kind") or "local").lower() == "local" else "sessionStorage"
        action = a.get("action", "get")
        key = a.get("key", "")
        if action == "get":
            if key:
                out = PAGE.evaluate("k => %s.getItem(k)" % kind, key)
            else:
                out = PAGE.evaluate("() => Object.fromEntries(Object.entries(%s))" % kind)
            emit(True, text=json.dumps(out, ensure_ascii=False))
        elif action == "set":
            PAGE.evaluate("([k, v]) => %s.setItem(k, v)" % kind, [key, a.get("value", "")])
            emit(True, text="Stored " + key)
        elif action == "clear":
            PAGE.evaluate("() => %s.clear()" % kind)
            emit(True, text="Cleared " + kind)
        else:
            emit(False, error="unknown storage action: " + action)
    else:
        emit(False, error="unknown op: " + op)

def main():
    for raw in sys.stdin:
        raw = raw.strip()
        if not raw:
            continue
        try:
            a = json.loads(raw)
        except Exception as e:
            emit(False, error="invalid JSON action: " + str(e))
            continue
        try:
            handle(a)
        except Exception as e:
            emit(False, error=type(e).__name__ + ": " + str(e))
        if a.get("op") == "__shutdown":
            break

main()
""".trimIndent()
}
