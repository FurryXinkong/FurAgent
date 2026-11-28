package net.xinkong.furagent.shared.skill

import org.json.JSONObject
import java.io.File

/**
 * Skill 目录布局规范（v2）。
 *
 * 一个 skill 就是一个自包含目录：
 * ```
 * skills/
 *   example_hello/
 *     config.json   ← 声明 + 配置（单一真相源）
 *     main.py       ← 纯执行代码（无头部元数据注释）
 *     skill.md      ← 使用教程（给人和 AI 看）
 * ```
 *
 * 采用目录化的收益：
 * 1. config.json 是声明的单一真相源——list() 不再需要为每个 skill 起一个 Python
 *    进程做 AST 解析（旧格式 N 个脚本 = N 次进程启动，每轮 Agent 循环都付这个代价）。
 * 2. skill.md 让 skill 真正成为「脚本 + 使用教程」，AI 调用时能读到完整说明。
 * 3. main.py 只管执行，职责单一。
 *
 * 不做旧的单文件 .py 格式兼容：创建一个新 skill 目录即按本规范生成三个文件。
 */
object SkillLayout {

    const val CONFIG_FILE = "config.json"
    const val MAIN_FILE = "main.py"
    const val DOC_FILE = "skill.md"

    /** skill 根目录（默认 ~/.furagent/skills）。 */
    fun root(scriptsDir: File): File = File(scriptsDir, "skills")

    /** 某个 skill 的目录。 */
    fun dir(scriptsDir: File, name: String): File = File(root(scriptsDir), name)

    fun config(scriptsDir: File, name: String): File = File(dir(scriptsDir, name), CONFIG_FILE)
    fun main(scriptsDir: File, name: String): File = File(dir(scriptsDir, name), MAIN_FILE)
    fun doc(scriptsDir: File, name: String): File = File(dir(scriptsDir, name), DOC_FILE)

    /** 列出所有合法 skill 目录（含 config.json 且含 main.py）。 */
    fun listDirs(scriptsDir: File): List<File> =
        root(scriptsDir).listFiles { f -> f.isDirectory && File(f, CONFIG_FILE).isFile && File(f, MAIN_FILE).isFile }
            ?.toList().orEmpty()

    /**
     * 从 config.json 解析 skill 声明。
     * 兼容两种写法：平铺（name/description/params/...）与 config 嵌套（声明在 config 对象里）。
     */
    fun parseDeclaration(file: File): Declaration? = try {
        val o = JSONObject(file.readText(Charsets.UTF_8))
        val name = o.optString("name", "").trim().ifBlank { file.parentFile.name }
        val description = o.optString("description", "").trim()
        val timeout = o.optInt("timeout", 60).coerceIn(1, 3600)
        val params = o.optJSONObject("params")
        val config = o.optJSONObject("config")
        val enabled = o.optBoolean("enabled", true)
        Declaration(name, description, timeout, params, config, enabled)
    } catch (e: Exception) {
        null
    }

    data class Declaration(
        val name: String,
        val description: String,
        val timeout: Int,
        val params: JSONObject?,
        val config: JSONObject?,
        val enabled: Boolean
    )

    /** 读取 skill.md 教程；不存在时返回空串。 */
    fun readDoc(scriptsDir: File, name: String): String = try {
        doc(scriptsDir, name).takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** 默认 skill.md 模板：名称 / 用途 / 参数 / 示例四段。 */
    fun docTemplate(name: String, description: String): String = buildString {
        appendLine("# $name")
        appendLine()
        appendLine("## 用途")
        appendLine(description.ifBlank { "（在这里说明这个 skill 做什么、什么时候该用）" })
        appendLine()
        appendLine("## 参数")
        appendLine("参数定义在 `config.json` 的 `params` 里，调用时按定义传入。")
        appendLine()
        appendLine("## 使用示例")
        appendLine("```")
        appendLine("（在这里写一段自然语言示例，例如：用这个 skill 查询北京天气）")
        appendLine("```")
    }

    /** 默认 config.json 模板（缩进 2 空格，便于阅读修改）。 */
    fun configTemplate(
        name: String,
        description: String,
        params: JSONObject?,
        config: JSONObject?,
        timeout: Int
    ): String = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("timeout", timeout)
        put("enabled", true)
        put("params", params ?: JSONObject())
        if (config != null && config.length() > 0) put("config", config)
    }.toString(2)

    /** 默认 main.py 模板：纯执行代码，从 stdin 读 JSON，向 stdout 写 JSON。 */
    fun mainTemplate(): String = listOf(
        "# -*- coding: utf-8 -*-",
        "# Skill 执行入口。声明在 config.json，本文件只负责执行。",
        "# 协议：stdin 读一行 JSON 参数，stdout 写一行 JSON 结果。",
        "#   成功: {\"ok\": true, \"result\": \"...\"}",
        "#   失败: {\"ok\": false, \"error\": \"...\"}",
        "# 配置项通过 args[\"_config\"] 注入。",
        "import json",
        "import sys",
        "",
        "",
        "def main():",
        "    try:",
        "        args = json.loads(sys.stdin.readline() or \"{}\")",
        "        cfg = args.get(\"_config\") or {}",
        "        # TODO: 在这里实现你的逻辑。args 是调用参数，cfg 是长期配置。",
        "        result = \"hello, \" + str(args.get(\"who\", \"world\"))",
        "        print(json.dumps({\"ok\": True, \"result\": result}, ensure_ascii=False))",
        "    except Exception as e:",
        "        print(json.dumps({\"ok\": False, \"error\": str(e)}, ensure_ascii=False))",
        "",
        "",
        "if __name__ == \"__main__\":",
        "    main()",
        ""
    ).joinToString("\n")

    /** 示例 skill 的 config.json：演示 params 与 config 两种声明。 */
    fun exampleConfig(): String = JSONObject().apply {
        put("name", "example_hello")
        put("description", "示例技能：向指定对象打招呼，演示参数传递与配置读取。")
        put("timeout", 60)
        put("enabled", true)
        put("params", JSONObject().apply {
            put("who", JSONObject().apply {
                put("type", "string")
                put("description", "要打招呼的对象")
                put("required", true)
            })
        })
        put("config", JSONObject().apply {
            put("greeting", JSONObject().apply {
                put("type", "string")
                put("description", "问候语")
                put("default", "你好")
            })
        })
    }.toString(2)

    /** 示例 skill 的 main.py：演示如何读参数与配置。 */
    fun exampleMain(): String = listOf(
        "# -*- coding: utf-8 -*-",
        "# 示例技能：向指定对象打招呼。声明在 config.json，本文件只负责执行。",
        "#",
        "# 提示：本脚本运行在 FurAgent 进程内，直接 import furagent_api 即可用",
        "#   emit(kind, prompt=...) / after(sec, ...) / every(sec, ...)  — 把工作交给 FurAgent 的待办工作台",
        "#   ask(prompt)                                              — 同步委派一件工作并等结果",
        "# 外部 Python 进程（不在 FurAgent 里）用同一个模块的 FurAgentAPI 类走 REST：",
        "#   from furagent_api import FurAgentAPI; api = FurAgentAPI(token=...)",
        "#   api.status() / api.chat(...) / api.events() / api.subscribe(...)",
        "# 详见 skill.md 的「外部 API」一节。",
        "import json",
        "import sys",
        "",
        "",
        "def main():",
        "    try:",
        "        args = json.loads(sys.stdin.readline() or \"{}\")",
        "        cfg = args.get(\"_config\") or {}",
        "        who = args.get(\"who\", \"world\")",
        "        greeting = cfg.get(\"greeting\", \"你好\")",
        "        result = \"{}，{}！\".format(greeting, who)",
        "        print(json.dumps({\"ok\": True, \"result\": result}, ensure_ascii=False))",
        "    except Exception as e:",
        "        print(json.dumps({\"ok\": False, \"error\": str(e)}, ensure_ascii=False))",
        "",
        "",
        "if __name__ == \"__main__\":",
        "    main()",
        ""
    ).joinToString("\n")

    /** 示例 skill 的 skill.md：作为「怎么写一个 skill」的规范文档。 */
    fun exampleDoc(): String = """# example_hello

示例技能：向指定对象打招呼。这个目录就是 FurAgent skill 的标准布局示例。

## 目录结构

一个 skill 就是一个自包含目录：

```
skills/example_hello/
  config.json   ← 声明（名称/描述/参数/配置/超时），单一真相源
  main.py       ← 纯执行代码，只管跑
  skill.md      ← 使用教程（本文件）
```

## 三个文件各管什么

- **config.json**：告诉 AI「这个 skill 叫什么、干什么、怎么调用」。
  AI 注册工具时读这里的 `description` + `params`，不需要解析代码。
- **main.py**：只负责执行。从 stdin 读一行 JSON 参数，向 stdout 写一行 JSON 结果。
  协议：成功 `{"ok": true, "result": "..."}`，失败 `{"ok": false, "error": "..."}`。
  配置项通过 `args["_config"]` 注入。
- **skill.md**：给你和 AI 看的使用教程——什么时候用、参数怎么填、有什么坑。

## 参数与配置的区别

- `params`（config.json）：每次调用都可能不同，AI 每次传，例如 `who`。
- `config`（config.json）：长期保存的值，例如 API Key、默认问候语。
  标记 `"secret": true` 的值会在 UI 里打码，且禁止 AI 写入，必须由用户手动填。

## 怎么写一个新 skill

1. 在 `skills/` 下建一个目录，例如 `skills/my_skill/`。
2. 照着本目录写三个文件：`config.json` / `main.py` / `skill.md`。
3. AI 会自动发现新 skill，并注册一个 `pytool_<name>` 工具。

## 事件 API（脚本在 FurAgent 进程内运行时可用）

`furagent_api` 由宿主注入，纯标准库，脚本可直接 import。它有两套用法：

**进程内快捷通道（无需网络/token）** —— 本 skill 的 main.py 属于这种：

```python
from furagent_api import emit, after, every, ask, result

emit(kind="build_failed", detail=log, prompt="诊断并修复构建")
after(90, kind="retry", prompt="检查服务是否恢复")
every(300, kind="heartbeat", prompt="巡检服务健康")
r = ask("总结今天的构建结果")   # 同步委派，等 FurAgent 干完（签名：ask(prompt, title='', priority=0)）
result(ok=True, value={"queued": True})            # 脚本最后一行返回值
```

`emit` 立即排工单，`after` 延时一次，`every` 周期性触发（每次完成后自动续期），
`ask` 同步委派。宿主从 stdout 解析 `FURAGENT_EVENT:` / `FURAGENT_ASK:` 协议行，
因此**不要往 stdout 打调试信息**，用 stderr。

**外部进程通道（REST，非 MCP）** —— 独立的 Python 脚本、CI、开发环境用这种：

```python
from furagent_api import FurAgentAPI

api = FurAgentAPI(token="<HttpFileServer 的 token>")  # 默认 127.0.0.1:8766
api.status()                                  # 运行状态与能力清单
api.chat("检查构建日志")                       # 提交任务，等完整回复
api.call_tool("furagent_kb_search", query="部署步骤")
api.sessions()                                # 会话列表
api.session(session_id)                       # 会话详情（含 messages）
api.events(limit=20)                          # 最近完成事件（支持 type/session_id 过滤）
e = api.wait_event(timeout=300)               # 阻塞等一个完成事件
api.submit(kind="ci_failed", prompt="修复 CI")  # 反向入站：把事件交给 FurAgent

# 推送模式：FurAgent 完成后主动 POST 到你的 webhook
api.subscribe("http://127.0.0.1:9000/furagent/event", secret="s3cr3t")
from furagent_api import serve_events
serve_events(9000, secret="s3cr3t", on_event=lambda ev: print(ev["type"]))
```

REST API 默认关闭，需在设置里开启（或写 `<configDir>/api_server.json` 的 `enabled`）。
鉴权复用 HttpFileServer 的 Bearer token。MCP 客户端也可用 `furagent_events` 工具
读同一份完成事件——两种协议看到的是同一事件流。

## 铁律

- 凡是「换个人/换个场景就可能不同」的值，一律走 `params` 或 `config`，禁止写死在代码里。
- 不要 `input()` 交互，不要往 stdout 打调试信息（用 stderr）。
- 所有异常都要捕获，返回 `{"ok": false, "error": "..."}`。"""
}
