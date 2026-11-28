package net.xinkong.furagent.shared.startup

import net.xinkong.furagent.shared.util.FileRecovery
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONArray
import java.io.File
import java.util.UUID

/**
 * 启动项存储的纯逻辑（双端唯一真相源）。平台层只提供数据目录。
 *
 * 落盘文件名固定 startup_items.json，双端一致；这样同一台设备重装/换端
 * 时数据格式不会分叉。读写全程 @Synchronized，避免启动执行与 UI 编辑打架。
 */
object StartupStoreCore {
    const val FILE_NAME = "startup_items.json"

    fun fileOf(baseDir: File): File = File(baseDir, FILE_NAME)

    @Synchronized
    fun load(baseDir: File): List<StartupItem> {
        val f = fileOf(baseDir)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                try { arr.optJSONObject(i)?.let { StartupItem.fromJson(it) } }
                catch (_: Exception) { null }
            }.sortedBy { it.order }
        } catch (e: Exception) {
            FileRecovery.backupCorrupted(f)
            emptyList()
        }
    }

    @Synchronized
    fun saveAll(baseDir: File, items: List<StartupItem>) {
        JsonFile.atomicWrite(fileOf(baseDir), JSONArray().apply {
            items.sortedBy { it.order }.forEach { put(it.toJson()) }
        }.toString())
    }

    @Synchronized
    fun add(baseDir: File, item: StartupItem) {
        val all = load(baseDir).toMutableList()
        all.removeAll { it.id == item.id }
        all.add(item)
        saveAll(baseDir, all)
    }

    @Synchronized
    fun remove(baseDir: File, id: String) {
        saveAll(baseDir, load(baseDir).filter { it.id != id })
    }

    @Synchronized
    fun setEnabled(baseDir: File, id: String, enabled: Boolean): StartupItem? {
        val all = load(baseDir).toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = all[idx].copy(enabled = enabled)
        all[idx] = updated
        saveAll(baseDir, all)
        return updated
    }

    /** 记录执行结果；只改这一条，不动其它配置。 */
    @Synchronized
    fun updateResult(baseDir: File, id: String, ok: Boolean, output: String, runAt: Long) {
        val all = load(baseDir).toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return
        all[idx] = all[idx].copy(lastOk = ok, lastRunAt = runAt, lastOutput = output.take(4000))
        saveAll(baseDir, all)
    }

    @Synchronized
    fun move(baseDir: File, id: String, delta: Int) {
        val all = load(baseDir).toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        val target = idx + delta
        if (idx < 0 || target < 0 || target >= all.size) return
        val a = all[idx]
        all[idx] = all[target].copy(order = a.order)
        all[target] = a.copy(order = all[target].order)
        // 顺序号本身也交换，避免重排后 order 重复导致下次排序不稳定
        val ordA = a.order
        all[idx] = all[idx].copy(order = all[target].order)
        all[target] = all[target].copy(order = ordA)
        saveAll(baseDir, all)
    }

    fun newId(): String = UUID.randomUUID().toString()
}
