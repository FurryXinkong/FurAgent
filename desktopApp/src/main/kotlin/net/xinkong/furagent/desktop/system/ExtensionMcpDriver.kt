package net.xinkong.furagent.desktop.system

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.core.mcp.McpClient
import net.xinkong.furagent.desktop.tools.PythonTools
import net.xinkong.furagent.shared.tools.ToolResult
import net.xinkong.furagent.shared.util.McpServerConfig
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Playwright MCP extension mode bridge.
 *
 * Python Playwright's connect_over_cdp only accepts http/ws endpoints; the official
 * `extension://` endpoint is understood by the Playwright MCP server, which ships
 * inside the Python playwright package together with its own Node runtime.
 * This driver starts that MCP server in stdio mode and reuses FurAgent's MCP client.
 */
object ExtensionMcpDriver {

    private val lock = Mutex()

    @Volatile
    private var client: McpClient? = null

    @Volatile
    private var browserChoice: String = "chrome"

    @Volatile
    private var lastError: String = ""

    @Volatile
    private var cachedPaths: DriverPaths? = null

    private data class DriverPaths(val node: String, val entry: String)

    data class Snapshot(
        val ready: Boolean,
        val browser: String,
        val toolCount: Int,
        val error: String
    )

    init {
        runCatching {
            Runtime.getRuntime().addShutdownHook(Thread {
                runCatching { close() }
            })
        }
    }

    fun status(): Snapshot {
        val state = client?.state?.value
        return Snapshot(
            ready = state == McpClient.State.Ready,
            browser = browserChoice,
            toolCount = client?.tools?.value?.size ?: 0,
            error = lastError
        )
    }

    private fun locateDriver(): DriverPaths? {
        cachedPaths?.let { return it }
        val py = PythonTools.getPythonPath() ?: return null
        return try {
            val pb = ProcessBuilder(
                py, "-c",
                "import playwright,os;d=os.path.join(os.path.dirname(playwright.__file__),'driver');" +
                        "print(os.path.join(d,'node.exe' if os.name=='nt' else 'node'));" +
                        "print(os.path.join(d,'package','lib','entry','mcp.js'))"
            )
            PlaywrightDriver.environment(pb)
            val p = pb.start()
            val lines = p.inputStream.bufferedReader(Charsets.UTF_8).readLines()
            p.waitFor(15, TimeUnit.SECONDS)
            if (lines.size >= 2 && lines[0].isNotBlank() && lines[1].isNotBlank()) {
                DriverPaths(lines[0].trim(), lines[1].trim()).also { cachedPaths = it }
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun ensure(browser: String): McpClient? {
        val normalized = if (browser.equals("msedge", ignoreCase = true) ||
            browser.equals("edge", ignoreCase = true)
        ) "msedge" else "chrome"
        val current = client
        if (current != null && browserChoice == normalized && current.state.value == McpClient.State.Ready) {
            return current
        }
        current?.shutdown()
        client = null
        val paths = locateDriver()
            ?: throw IllegalStateException("Playwright is not installed. In a source checkout run 'python -m pip install playwright'; in a packaged build, reinstall the release.")
        val config = McpServerConfig(
            id = "furagent-browser-extension",
            name = "FurAgent Browser Extension",
            transport = "stdio",
            command = paths.node,
            args = listOf(
                paths.entry,
                "--extension",
                "--browser", normalized,
                // Screenshots/PDFs often go to FurAgent's temp dir outside the MCP workspace root.
                "--allow-unrestricted-file-access"
            )
        )
        // The first call may cold-start Chrome before the extension handshake completes.
        val fresh = McpClient(config, requestTimeoutMs = 90_000L)
        fresh.connect()
        if (fresh.state.value != McpClient.State.Ready) {
            val reason = (fresh.state.value as? McpClient.State.Error)?.msg ?: "unknown error"
            fresh.shutdown()
            lastError = reason
            throw IllegalStateException("Playwright extension MCP failed to start: $reason")
        }
        client = fresh
        browserChoice = normalized
        lastError = ""
        return fresh
    }

    /** List available Playwright MCP tools for the connected browser. */
    suspend fun listTools(browser: String): ToolResult = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val c = ensure(browser)
                    ?: return@withLock ToolResult.fail("Playwright driver was not found.")
                val tools = c.tools.value.sortedBy { it.name }
                if (tools.isEmpty()) {
                    return@withLock ToolResult.ok("Connected to the browser extension, but it reported no tools yet.")
                }
                val lines = tools.map { tool ->
                    "- ${tool.name}: ${tool.description.take(220).replace('\n', ' ')}"
                }
                ToolResult.ok(
                    "Playwright MCP tools for the connected browser (${browserChoice} extension):\n" +
                            lines.joinToString("\n") +
                            "\nCommon picks: browser_navigate, browser_snapshot, browser_click, " +
                            "browser_evaluate, browser_tabs, browser_take_screenshot."
                )
            } catch (e: Exception) {
                ToolResult.fail("Unable to list browser extension tools: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Call one Playwright MCP tool. arguments must be a JSON object. */
    suspend fun call(tool: String, arguments: JSONObject, browser: String): ToolResult =
        withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    if (tool.isBlank()) return@withLock ToolResult.fail("A tool name is required.")
                    val first = ensure(browser)
                        ?: return@withLock ToolResult.fail("Playwright driver was not found.")
                    val result = first.callTool(tool, arguments)
                    if (result.success || !isConnectionLoss(result.output)) return@withLock result
                    // The MCP process or its extension channel went away between calls.
                    // Reconnect once; only connection-stage failures are retried, so a
                    // click that already executed is never sent twice.
                    client?.shutdown()
                    client = null
                    val second = ensure(browser)
                        ?: return@withLock ToolResult.fail("Playwright driver was not found.")
                    second.callTool(tool, arguments)
                } catch (e: Exception) {
                    ToolResult.fail("Browser extension call failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }

    private fun isConnectionLoss(message: String): Boolean {
        val text = message.lowercase()
        // Only connection-stage failures are retryable; a failed click/action that
        // already executed must never be re-sent. "Target closed" here means the
        // extension channel itself went away (worker restart / tab gone), which is
        // exactly the case the single reconnect below is designed to recover.
        return "未就绪" in text ||
                "extension not connected" in text ||
                "extension disconnected" in text ||
                "session is not available" in text ||
                "target page, context or browser has been closed" in text
    }

    /** Release the MCP process and the browser debugger session. */
    fun close() {
        val current = client ?: return
        client = null
        runCatching { current.shutdown() }
        lastError = ""
    }
}
