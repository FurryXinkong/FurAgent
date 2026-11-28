package net.xinkong.furagent.shared.startup

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 启动项管理工具的共享逻辑（双端唯一真相源）。
 *
 * 暴露给 AI 一个 `startup_item` 工具，op：
 *  - list   列出全部启动项
 *  - add    新增（type 支持 builtin_script / command / external_script）
 *  - update 按 id 修改任意字段
 *  - remove 按 id 删除
 *  - toggle 按 id 启用/禁用
 *  - run    立即执行一条
 *
 * 平台的差异只在「立即执行」：由 [runNow] 注入；其余 op 全是纯存储操作。
 */
object StartupToolsCore {

    const val TOOL_NAME = "startup_item"
    const val TOOL_DESCRIPTION =
        "Manage FurAgent startup items — scripts/commands that run automatically when FurAgent starts. " +
        "op=list lists all items with id/name/type/target/enabled/order; " +
        "op=add creates one (requires name, type, target; type=builtin_script uses a deployed script name, " +
        "type=command uses a shell command, type=external_script uses an absolute script path; " +
        "optional args as JSON string for builtin_script, timeout_sec, enabled, order); " +
        "op=update modifies fields by item_id; op=remove deletes by item_id; " +
        "op=toggle enables/disables by item_id (optional enabled bool); " +
        "op=run executes one item now by item_id. " +
        "Use this when the user asks to set up something to run on FurAgent startup, " +
        "like deploying a script, initializing the environment, or auto-starting a service."

    val PARAMS_SCHEMA = """{"type":"object","properties":{"op":{"type":"string","enum":["list","add","update","remove","toggle","run"]},"item_id":{"type":"string"},"name":{"type":"string"},"type":{"type":"string","enum":["builtin_script","command","external_script"]},"target":{"type":"string"},"args":{"type":"string"},"timeout_sec":{"type":"integer"},"enabled":{"type":"boolean"},"order":{"type":"integer"}},"required":["op"]}"""

    /** 平台注入：立即执行一条，返回 (ok, output)。 */
    var runNow: suspend (File, StartupItem) -> Pair<Boolean, String> = { _, _ ->
        false to "当前平台不支持立即执行"
    }

    suspend fun execute(baseDir: File, args: JSONObject): String {
        val op = args.optString("op", "").lowercase()
        return when (op) {
            "list" -> doList(baseDir)
            "add" -> doAdd(baseDir, args)
            "update" -> doUpdate(baseDir, args)
            "remove" -> doRemove(baseDir, args)
            "toggle" -> doToggle(baseDir, args)
            "run" -> doRun(baseDir, args)
            else -> fail("op 只能是 list / add / update / remove / toggle / run")
        }
    }

    private fun doList(baseDir: File): String {
        val items = StartupStoreCore.load(baseDir)
        if (items.isEmpty()) return ok("还没有启动项。用 op=add 新增。")
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        return ok("共 ${items.size} 个启动项：\n${arr.toString(2)}")
    }

    private fun doAdd(baseDir: File, args: JSONObject): String {
        val name = args.optString("name", "").trim()
        val type = StartupItem.normalize(args.optString("type", ""))
        val target = args.optString("target", "").trim()
        if (name.isBlank()) return fail("name 不能为空")
        if (target.isBlank()) return fail("target 不能为空")
        val item = StartupItem(
            id = StartupStoreCore.newId(),
            name = name, type = type, target = target,
            args = args.optString("args", "").trim(),
            enabled = args.optBoolean("enabled", true),
            timeoutSec = args.optInt("timeout_sec", 60).coerceIn(1, 3600),
            order = args.optInt("order", 999)
        )
        StartupStoreCore.add(baseDir, item)
        return ok("已新增启动项「$name」(id=${item.id}, type=$type)。FurAgent 下次启动会自动执行。")
    }

    private fun doUpdate(baseDir: File, args: JSONObject): String {
        val id = args.optString("item_id", "").trim()
        if (id.isBlank()) return fail("item_id 不能为空")
        val all = StartupStoreCore.load(baseDir).toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return fail("找不到 id=$id，先用 op=list 查看")
        val cur = all[idx]
        val updated = cur.copy(
            name = if (args.has("name")) args.optString("name").trim() else cur.name,
            type = if (args.has("type")) StartupItem.normalize(args.optString("type")) else cur.type,
            target = if (args.has("target")) args.optString("target").trim() else cur.target,
            args = if (args.has("args")) args.optString("args").trim() else cur.args,
            timeoutSec = if (args.has("timeout_sec")) args.optInt("timeout_sec").coerceIn(1, 3600) else cur.timeoutSec,
            enabled = if (args.has("enabled")) args.optBoolean("enabled") else cur.enabled,
            order = if (args.has("order")) args.optInt("order") else cur.order
        )
        all[idx] = updated
        StartupStoreCore.saveAll(baseDir, all)
        return ok("已更新启动项「${updated.name}」。")
    }

    private fun doRemove(baseDir: File, args: JSONObject): String {
        val id = args.optString("item_id", "").trim()
        if (id.isBlank()) return fail("item_id 不能为空")
        val item = StartupStoreCore.load(baseDir).firstOrNull { it.id == id }
            ?: return fail("找不到 id=$id")
        StartupStoreCore.remove(baseDir, id)
        return ok("已删除启动项「${item.name}」。")
    }

    private fun doToggle(baseDir: File, args: JSONObject): String {
        val id = args.optString("item_id", "").trim()
        if (id.isBlank()) return fail("item_id 不能为空")
        val enabled = if (args.has("enabled")) args.optBoolean("enabled") else true
        val updated = StartupStoreCore.setEnabled(baseDir, id, enabled)
            ?: return fail("找不到 id=$id")
        return ok("启动项「${updated.name}」已${if (enabled) "启用" else "禁用"}。")
    }

    private suspend fun doRun(baseDir: File, args: JSONObject): String {
        val id = args.optString("item_id", "").trim()
        if (id.isBlank()) return fail("item_id 不能为空")
        val item = StartupStoreCore.load(baseDir).firstOrNull { it.id == id }
            ?: return fail("找不到 id=$id")
        val (ok, output) = runNow(baseDir, item)
        StartupStoreCore.updateResult(baseDir, id, ok, output, System.currentTimeMillis())
        return if (ok) ok("启动项「${item.name}」执行成功：\n$output")
               else fail("启动项「${item.name}」执行失败：\n$output")
    }

    private fun ok(text: String) = "OK：$text"
    private fun fail(text: String) = "FAILED：$text"
}
