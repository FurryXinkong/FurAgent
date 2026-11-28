package net.xinkong.furagent.shared.rules

import net.xinkong.furagent.shared.rules.FileEventRules.Rule
import net.xinkong.furagent.shared.rules.FileEventRules.Snapshot
import net.xinkong.furagent.shared.util.JsonFile
import java.io.File

/**
 * 文件事件规则的落盘入口。
 *
 * 目录由调用方给：桌面 `<dataDir>/rules`，手机 `<filesDir>/rules`。
 * 两份文件：
 *  - rules.json      —— AI 写的审查规则（唯一事实来源，可直接编辑）
 *  - snapshots.json  —— 上次扫描的文件快照（引擎内部状态，用户不用碰）
 *
 * 与 WakeStore 同一范式：宽松读、原子写、坏数据回退空表而不是让引擎停摆。
 */
object RuleStore {

    private const val DIR = "rules"
    private const val RULES_FILE = "rules.json"
    private const val SNAPSHOTS_FILE = "snapshots.json"

    fun dirOf(baseDir: File): File = File(baseDir, DIR)
    fun rulesFileOf(baseDir: File): File = File(dirOf(baseDir), RULES_FILE)
    fun snapshotsFileOf(baseDir: File): File = File(dirOf(baseDir), SNAPSHOTS_FILE)

    fun loadRules(baseDir: File): List<Rule> {
        val f = rulesFileOf(baseDir)
        if (!f.isFile) return emptyList()
        return runCatching { FileEventRules.parseRules(f.readText(Charsets.UTF_8)) }
            .getOrElse { emptyList() }
    }

    fun saveRules(baseDir: File, rules: List<Rule>): List<Rule> {
        JsonFile.atomicWrite(rulesFileOf(baseDir), FileEventRules.serializeRules(rules))
        return rules
    }

    /** 新增或替换一条规则（按 id）。 */
    fun upsertRule(baseDir: File, rule: Rule): List<Rule> {
        val all = loadRules(baseDir).toMutableList()
        val idx = all.indexOfFirst { it.id == rule.id }
        if (idx >= 0) all[idx] = rule else all.add(rule)
        return saveRules(baseDir, all)
    }

    fun removeRule(baseDir: File, id: String): List<Rule> =
        saveRules(baseDir, loadRules(baseDir).filterNot { it.id == id })

    fun loadSnapshots(baseDir: File): Map<String, Snapshot> {
        val f = snapshotsFileOf(baseDir)
        if (!f.isFile) return emptyMap()
        return runCatching { FileEventRules.parseSnapshots(f.readText(Charsets.UTF_8)) }
            .getOrElse { emptyMap() }
    }

    fun saveSnapshots(baseDir: File, snapshots: Map<String, Snapshot>) {
        JsonFile.atomicWrite(snapshotsFileOf(baseDir), FileEventRules.serializeSnapshots(snapshots))
    }
}
