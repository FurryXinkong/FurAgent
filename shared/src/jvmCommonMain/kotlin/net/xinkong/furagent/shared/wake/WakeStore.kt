package net.xinkong.furagent.shared.wake

import java.io.File

/**
 * 作息配置的落盘入口（桌面与手机共用）。
 *
 * 目录由调用方给：桌面是 `<dataDir>/wake`，手机是 `<filesDir>/wake`。
 * 之所以只放这一份读写逻辑，是因为两端 UI、AI 工具、引擎都要改同一份 `schedule.json`，
 * 各写一遍必然出现"UI 改的法引擎读不到"这类问题。
 */
object WakeStore {

    private const val FILE_NAME = "schedule.json"
    private const val SPOKEN_NAME = "spoken.json"

    fun dirOf(baseDir: File): File = File(baseDir, "wake")

    fun fileOf(baseDir: File): File = File(dirOf(baseDir), FILE_NAME)

    fun spokenFileOf(baseDir: File): File = File(dirOf(baseDir), SPOKEN_NAME)

    /** 读配置；文件不存在时写一份默认的，让用户知道有这么个文件、能直接改。 */
    fun load(baseDir: File): WakeSchedule {
        val f = fileOf(baseDir)
        if (!f.isFile) {
            write(baseDir, WakeSchedule.DEFAULT)
            return WakeSchedule.DEFAULT
        }
        return runCatching { WakeSchedule.fromJson(f.readText(Charsets.UTF_8)) }
            .getOrElse { WakeSchedule.DEFAULT }
    }

    /**
     * 写配置（自动夹到安全区间），返回实际生效的那份。
     *
     * 写完必须回读比对：只调用 write 不验证，配置文件被占用/只读时会静默失败，
     * 界面却显示"已保存"——主对话绑定就是这样丢的。
     */
    fun save(baseDir: File, schedule: WakeSchedule): WakeSchedule {
        val normalized = schedule.normalized()
        write(baseDir, normalized)
        val onDisk = runCatching { load(baseDir) }.getOrNull()
        if (onDisk != normalized) {
            throw java.io.IOException("Wake schedule write verification failed at ${fileOf(baseDir).absolutePath}")
        }
        return normalized
    }

    /** 只覆盖给出的键，其余保留。 */
    fun patch(baseDir: File, patchJson: String): WakeSchedule =
        save(baseDir, load(baseDir).patched(patchJson))

    /** 绑定唯一主对话。 */
    fun bind(baseDir: File, sessionId: String): WakeSchedule =
        save(baseDir, load(baseDir).copy(primarySessionId = sessionId.trim()))

    fun unbind(baseDir: File): WakeSchedule =
        save(baseDir, load(baseDir).copy(primarySessionId = ""))

    private fun write(baseDir: File, schedule: WakeSchedule) {
        runCatching {
            val f = fileOf(baseDir)
            f.parentFile?.mkdirs()
            f.writeText(schedule.toPrettyString(), Charsets.UTF_8)
        }
    }
}
