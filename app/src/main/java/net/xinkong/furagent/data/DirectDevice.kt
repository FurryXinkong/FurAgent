package net.xinkong.furagent.data

import net.xinkong.furagent.shared.util.describe

import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.util.DirectDevice
import net.xinkong.furagent.shared.util.DirectDeviceJsonCodec
import net.xinkong.furagent.shared.util.DirectDeviceListOps
import net.xinkong.furagent.shared.util.FileRecovery
import java.io.File

/**
 * 直连设备本地存储（Android）。
 * 数据类 DirectDevice 已移入 shared，这里只负责 SharedPreferences / 文件持久化。
 */
object DirectDeviceStore {
    private const val FILE_NAME = "direct_devices.json"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun atomicWrite(target: File, content: String) {
        net.xinkong.furagent.shared.util.JsonFile.atomicWrite(target, content)
    }

    /**
     *   - 数组元素不是 object → 跳过
     *   - 单条字段缺失/类型异常 → 单条 try-catch 跳过
     *   - 顶层反序列化失败 → FileRecovery 备份损坏文件
     */
    fun list(context: Context): List<DirectDevice> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        val result = DirectDeviceJsonCodec.parseList(f.readText(Charsets.UTF_8)) { msg ->
            AgentLogger.log("DIRECT", msg)
        }
        if (result == null) {
            AgentLogger.log("DIRECT", "读取直连设备失败，已备份损坏文件")
            FileRecovery.backupCorrupted(f)
            return emptyList()
        }
        return result
    }

    fun save(context: Context, list: List<DirectDevice>) {
        try {
            atomicWrite(file(context), DirectDeviceJsonCodec.serializeList(list))
        } catch (e: Exception) {
            AgentLogger.log(
                "DIRECT",
                "保存直连设备失败（${list.size} 个）：${e.describe}"
            )
        }
    }

    fun add(context: Context, device: DirectDevice) {
        save(context, DirectDeviceListOps.add(list(context), device))
    }

    fun update(context: Context, device: DirectDevice) {
        val current = list(context)
        val updated = DirectDeviceListOps.update(current, device)
        if (updated !== current) save(context, updated)
    }

    fun remove(context: Context, id: String) {
        save(context, DirectDeviceListOps.remove(list(context), id))
    }

    fun touch(context: Context, id: String) {
        val current = list(context)
        val updated = DirectDeviceListOps.touch(current, id, System.currentTimeMillis())
        if (updated !== current) save(context, updated)
    }
}