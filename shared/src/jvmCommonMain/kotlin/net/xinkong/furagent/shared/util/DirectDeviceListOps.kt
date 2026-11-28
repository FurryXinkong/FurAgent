package net.xinkong.furagent.shared.util

/**
 * 直连设备列表的纯变换逻辑（双端唯一真相源）。
 *
 * 两端的 DirectDeviceStore 只负责「读文件 → 调这里 → 写文件」，
 * 以免 add/update/remove/touch 的去重口径逐渐漂移。
 */
object DirectDeviceListOps {

    /** 新设备置顶，按 id 或 host+port+token 去重。 */
    fun add(devices: List<DirectDevice>, device: DirectDevice): List<DirectDevice> =
        buildList {
            add(device)
            addAll(devices.filterNot {
                it.id == device.id ||
                    (it.host == device.host && it.port == device.port && it.token == device.token)
            })
        }

    /** 按 id 替换；找不到时返回原列表，调用方可据此跳过写盘。 */
    fun update(devices: List<DirectDevice>, device: DirectDevice): List<DirectDevice> {
        if (devices.none { it.id == device.id }) return devices
        return devices.map { if (it.id == device.id) device else it }
    }

    fun remove(devices: List<DirectDevice>, id: String): List<DirectDevice> =
        devices.filterNot { it.id == id }

    /** 更新 lastSeenAt；找不到时返回原列表。 */
    fun touch(devices: List<DirectDevice>, id: String, nowMs: Long): List<DirectDevice> {
        if (devices.none { it.id == id }) return devices
        return devices.map { if (it.id == id) it.copy(lastSeenAt = nowMs) else it }
    }
}
