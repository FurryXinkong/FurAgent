package net.xinkong.furagent.desktop.tools

import net.xinkong.furagent.shared.util.str
import net.xinkong.furagent.shared.util.strOr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.core.DownloadManager
import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.desktop.system.ExtensionMcpDriver
import net.xinkong.furagent.desktop.system.PlaywrightDriver
import net.xinkong.furagent.shared.tools.ToolResult
import org.json.JSONObject
import java.io.File
import java.awt.Desktop
import java.net.URI

/**
 * 浏览器自动化工具（`browser`）：基于 Python Playwright（仅桌面端）。
 *
 * 浏览器会话常驻：第一条动作带 headed/channel/user_data_dir/cdp 初始化一次，
 * 之后所有动作复用同一个 page，直到 op=close。真人可在有头窗口里过验证/登录，
 * 随后 bot 在同一页面继续操作。
 *
 * 所有协议文本（description / 错误）英文，AI 可见。
 */
object BrowserTools {

    const val TOOL_NAME = "browser"

    /** Playwright 包缺失时的说明：随安装包分发，开发环境手装。 */
    private const val PACKAGE_MISSING =
        "missing - it ships with packaged builds; in a dev checkout run: python -m pip install playwright"

    val TOOLS = listOf(
        ToolDef(
            name = TOOL_NAME,
            displayName = "Browser",
            description = "Real browser automation backed by Playwright driving the system Edge or Chrome. " +
                    "Use this for JavaScript-rendered pages, structured interaction, screenshots, and logged-in sessions. " +
                    "op=status reports the Python package, the detected system browser and the session state. " +
                    "The tool drives the Microsoft Edge or Google Chrome already installed on the machine and never " +
                    "downloads a browser of its own; channel=chrome or channel=msedge pins one, otherwise the detected " +
                    "browser is used. " +
                    "The browser session stays alive across calls until op=close. The first action fixes " +
                    "headed/channel/user_data_dir/cdp for the whole session; close and reopen to change them. " +
                    "op=navigate opens a URL; op=read dumps the CURRENT page: use view=text (default, visible " +
                    "text only, cheapest) or view=interactive (buttons/links/inputs and their text) first, " +
                    "view=full only when you cannot find what you need — full pages are large and never cache. " +
                    "op=read_many reads all open tabs in one call (with view and max_chars_per_tab) — use it when " +
                    "you need to compare several tabs; dump=title/html/links is also supported; " +
                    "use read after navigation or manual login/CAPTCHA; " +
                    "op=snapshot returns an ARIA tree (mode=ai adds element refs when supported); " +
                    "op=click/fill/type/press/select/hover locate elements by selector, role+name, label, or text; " +
                    "click supports button/count/force; type supports delay_ms; " +
                    "op=wait_for waits for text, selector, URL or ms; op=scroll scrolls the page or a selector; " +
                    "op=resize sets the viewport; op=storage reads/writes localStorage or sessionStorage; op=back goes back; " +
                    "op=tabs manages tabs (list/new/select/close); " +
                    "op=screenshot saves a PNG (selector for element shots); " +
                    "op=pdf saves a PDF (landscape/scale); op=upload sets file inputs; " +
                    "op=cookie lists/sets/deletes/clears; op=eval runs JavaScript. " +
                    "headed=true opens a visible window so the user can take part in sign-in or CAPTCHA when a site asks. " +
                    "Sign-in workflow: call browser with headed=true and state=<name>, open the target site, let the user " +
                    "sign in in that window once, then op=read to confirm and op=state_save. Later runs with the same " +
                    "state=<name> resume signed in. Login state lives in FurAgent's own data dir; " +
                    "op=status lists saved profiles, op=state_save saves mid-session, op=state_import loads a cookies.txt the user exported, " +
                    "op=state_export writes one back. channel=msedge/chrome launches that browser binary with a fresh " +
                    "profile; user_data_dir points at a dedicated profile dir you own. cdp=<endpoint> attaches to a " +
                    "browser the user started with remote debugging. " +
                    "BROWSER DECISION: for any task on a real website (logged-in tabs, JS-rendered pages, " +
                    "clicking/filling, screenshots of the user's actual browser), FIRST call op=status and " +
                    "check the BROWSER EXTENSION line. If the extension is connected (MCP session ready), " +
                    "USE extension mode — it drives the user's real signed-in tabs and costs no new login. " +
                    "Only fall back to Playwright automation (headed/state/cdp) or web/http_request when the " +
                    "extension is not available or the task is pure text fetch. " +
                    "op=extension_install deploys FurAgent's bundled extension (Chrome AND Edge) and opens " +
                    "the matching browser settings: pass channel=msedge for Edge, channel=chrome for Chrome; " +
                    "when omitted the detected system browser is used. Load that folder once in developer mode, " +
                    "then op=extension_tools and op=extension_call drive tabs the user is already signed in to. " +
                    "op=status also reports extension deployment and MCP session state; handshake is automatic. " +
                    "op=extension_tools lists Playwright MCP tools; op=extension_call invokes one with " +
                    "tool=<name> and mcp_args=<json object>; op=extension_close releases the MCP process. " +
                    "Extension mode uses the user's real browser profile, so login state is already there.",
            paramsSchema = """{"type":"object","properties":{"op":{"type":"string","enum":["status","navigate","read","read_many","snapshot","click","fill","press","select","hover","wait_for","back","scroll","resize","storage","type","tabs","screenshot","pdf","upload","cookie","eval","close","extension_install","extension_tools","extension_call","extension_close","state_save","state_import","state_export"]},"url":{"type":"string","description":"URL for navigate, or URL glob for wait_for"},"dump":{"type":"string","enum":["text","html","links","title"],"description":"output kind for read, default text"},"view":{"type":"string","enum":["text","interactive","full"],"description":"page-read detail level: text (visible text only, cheapest), interactive (buttons/links/inputs and their text), full (complete page HTML; use only when text/interactive is not enough). Start with text or interactive."},"max_chars_per_tab":{"type":"integer","description":"char cap per tab for op=read_many, default 4000"},"selector":{"type":"string","description":"CSS selector"},"role":{"type":"string","description":"ARIA role for semantic locator, e.g. button"},"name":{"type":"string","description":"accessible name paired with role"},"label":{"type":"string","description":"label text for semantic locator"},"text":{"type":"string","description":"visible text for semantic locator"},"value":{"type":"string","description":"value for fill/select"},"key":{"type":"string","description":"key name for press, default Enter"},"code":{"type":"string","description":"JavaScript expression for eval"},"eval":{"type":"string","description":"extra JS expression appended to read/navigate output"},"path":{"type":"string","description":"output path for screenshot; for state_import this is the absolute path of the cookies.txt/state file to read"},"full_page":{"type":"boolean","description":"full-page screenshot"},"headed":{"type":"boolean","description":"visible browser window for manual login/CAPTCHA"},"channel":{"type":"string","description":"browser to drive: msedge (Edge) or chrome; omit to follow the detected system browser. Extension mode supports both Edge and Chrome and uses the real signed-in profile"},"user_data_dir":{"type":"string","description":"dedicated profile directory owned by FurAgent for persistent login state"},"cdp":{"type":"string","description":"CDP endpoint of a browser the user started with remote debugging"},"wait_until":{"type":"string","enum":["load","domcontentloaded","networkidle"],"description":"default load"},"ms":{"type":"integer","description":"milliseconds for wait_for"},"action":{"type":"string","description":"sub-action for tabs (list/new/select/close), cookie (list/set/delete/clear), storage (get/set/clear)"},"index":{"type":"integer","description":"tab index for tabs select/close"},"paths":{"type":"array","items":{"type":"string"},"description":"file paths for upload"},"paper":{"type":"string","enum":["A4","Letter"],"description":"PDF paper size, default A4"},"state":{"type":"string","description":"named login-state profile (cookies+localStorage), default \"default\"; saved on close and loaded on open"},"save_to":{"type":"string","description":"target state name or absolute path for state_save and state_import (where imported cookies are written); pass state_import source file in path"},"format":{"type":"string","enum":["json","cookies.txt"],"description":"output format for state_export, default json"},"button":{"type":"string","enum":["left","right","middle"],"description":"mouse button for click"},"count":{"type":"integer","description":"click count"},"force":{"type":"boolean","description":"bypass actionability checks"},"dx":{"type":"integer","description":"horizontal scroll delta"},"dy":{"type":"integer","description":"vertical scroll delta"},"width":{"type":"integer","description":"viewport width for resize"},"height":{"type":"integer","description":"viewport height for resize"},"kind":{"type":"string","enum":["local","session"],"description":"storage kind"},"delay_ms":{"type":"integer","description":"per-key delay for type"},"landscape":{"type":"boolean","description":"PDF landscape"},"scale":{"type":"number","description":"PDF scale 0.1-2"},"mode":{"type":"string","description":"snapshot mode, e.g. ai"},"timeout_sec":{"type":"integer","description":"action timeout, default 30"},"tool":{"type":"string","description":"MCP tool name for op=extension_call"},"mcp_args":{"type":"string","description":"JSON object string of arguments for the MCP tool"}},"required":["op"]}""",
        )
    )

    data class ToolDef(val name: String, val displayName: String, val description: String, val paramsSchema: String)

    suspend fun execute(name: String, args: JSONObject): ToolResult? {
        if (name != TOOL_NAME) return null
        return when (args.str("op").lowercase()) {
            "status" -> doStatus()
            "extension_install" -> doExtensionInstall(channelOf(args))
            "extension_tools" -> ExtensionMcpDriver.listTools(channelOf(args))
            "extension_call" -> {
                val tool = args.str("tool")
                if (tool.isBlank()) return ToolResult.fail("tool is required, e.g. browser_navigate.")
                val raw = args.str("mcp_args")
                val mcpArgs = if (raw.isEmpty()) JSONObject() else runCatching { JSONObject(raw) }.getOrNull()
                    ?: return ToolResult.fail("mcp_args must be a JSON object, e.g. {\"url\":\"https://example.com\"}.")
                ExtensionMcpDriver.call(tool, mcpArgs, channelOf(args))
            }
            "extension_close" -> {
                ExtensionMcpDriver.close()
                ToolResult.ok("Browser extension session released. The debugging bar closes with it.")
            }
            else -> PlaywrightDriver.run(args.toString())
        }
    }

    private fun doStatus(): ToolResult {
        val py = PlaywrightDriver.python() ?: return ToolResult.ok(
            "Python 3 is required for the browser tool but was not found.\n" +
                    "Place a Python 3 interpreter via the bundled Python build, or configure a Python path."
        )
        val installed = PlaywrightDriver.playwrightInstalled()
        val sys = PlaywrightDriver.systemBrowser()
        return ToolResult.ok(
            "Playwright browser tool (Python backend)\n" +
                    "Python: $py\n" +
                    "Playwright package: ${if (installed) "installed" else PACKAGE_MISSING}\n" +
                    "System browser: ${sys?.let { it.label + " (channel=" + it.channel + ", " + it.path + ")" } ?: "none detected - install Microsoft Edge or Google Chrome"}\n" +
                    "Browser engine: the installed browser above, driven by Playwright (FurAgent downloads no browser)\n" +
                    "Browser data dir: ${PlaywrightDriver.baseDir().absolutePath}\n" +
                    "Active session: ${if (PlaywrightDriver.hasSession()) "yes (op=close to release)" else "none"}\n" +
                    "Saved login states: ${PlaywrightDriver.listStates().joinToString(", ").ifBlank { "none" }}\n" +
                    "Headed mode stays open across calls; use op=read after manual login/CAPTCHA.\n" +
                    "SIGN-IN GUIDE: (1) browser(op=navigate, url=<site>, headed=true, state=<name>) opens a visible window " +
                    "that stays open across calls; (2) let the user sign in in that window; (3) op=read to confirm; " +
                    "(4) op=state_save to persist. Later runs with the same state=<name> resume signed in. " +
                    "A fresh headed state is the path for any site the user wants to sign in to.\n" +
                    "BROWSER EXTENSION: ${extensionStateText()}." +
                    " After loading it once in the browser, op=extension_tools lists the MCP tools and " +
                    "op=extension_call drives the user's existing signed-in tabs; " +
                    "the connection handshake is automatic and the connect page closes itself. " +
                    "MCP session: ${extensionSessionText()}. " +
                    "Use op=extension_close to release the MCP process and the debugging bar." 
        )
    }

    private fun extensionDeployed(): Boolean {
        val dir = PlaywrightDriver.extensionDir()
        return File(dir, "manifest.json").isFile && File(dir, "background.js").isFile
    }

    private fun extensionStateText(): String =
        if (extensionDeployed()) "deployed at ${PlaywrightDriver.extensionDir().absolutePath}"
        else "run op=extension_install to deploy"

    private fun extensionSessionText(): String {
        val snapshot = ExtensionMcpDriver.status()
        val head = if (snapshot.ready) "connected (${snapshot.toolCount} tools, ${snapshot.browser})" else "idle"
        return if (snapshot.error.isBlank()) head else "$head; last error: ${snapshot.error}"
    }

    /** 没有显式 channel 时跟随系统已装浏览器（Windows 上通常先检测到 Edge）。 */
    private fun channelOf(args: JSONObject): String {
        val explicit = args.str("channel").lowercase()
        if (explicit == "msedge" || explicit == "edge") return "msedge"
        if (explicit == "chrome") return "chrome"
        return PlaywrightDriver.systemBrowser()?.channel ?: "chrome"
    }

    private suspend fun doExtensionInstall(channel: String): ToolResult = withContext(Dispatchers.IO) {
        try {
            val dir = PlaywrightDriver.ensureExtension()
            val isEdge = channel == "msedge"
            val extPage = if (isEdge) "edge://extensions" else "chrome://extensions"
            val label = if (isEdge) "Microsoft Edge" else "Google Chrome"
            val openedDir = runCatching { Desktop.getDesktop().open(dir) }.isSuccess
            val openedPage = runCatching { Desktop.getDesktop().browse(URI(extPage)) }.isSuccess
            ToolResult.ok(
                "FurAgent Browser Bridge deployed to ${dir.absolutePath}. It is bundled with every " +
                        "FurAgent install; browsers require this one-time manual load per user. " +
                        "Target browser: $label (channel=$channel). " +
                        "Folder: ${if (openedDir) "opened" else "open it manually at ${dir.absolutePath}"}. " +
                        "Extensions page: ${if (openedPage) "opened" else "open $extPage manually"}. " +
                        "Enable Developer mode and load that folder as an unpacked extension in $label. " +
                        "The extension works in both Chrome and Edge; load it in the browser you will use. " +
                        "Then use browser(op=extension_tools, channel=$channel) and " +
                        "browser(op=extension_call, channel=$channel, tool=<name>, mcp_args=<json>) " +
                        "to drive the signed-in tabs. Connections are automatic after that." 
            )
        } catch (e: Exception) {
            ToolResult.fail("Extension deployment failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

}
