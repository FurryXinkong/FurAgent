package net.xinkong.furagent.desktop.data

import org.json.JSONObject
import java.io.File

/** scrcpy 投屏参数，字段为空或 0 表示使用 scrcpy 默认值。 */
data class ScrcpyProfile(
    val videoBitRate: String = "",
    val maxFps: Int = 0,
    val maxSize: Int = 0,
    val turnScreenOff: Boolean = false,
    val stayAwake: Boolean = false,
    val noAudio: Boolean = false,
    val fallbackPort: Int = 0
)

object ScrcpySettingsStore {
    private const val FILE_NAME = "scrcpy_settings.json"

    fun load(): ScrcpyProfile {
        val f = File(DesktopPaths.configDir(), FILE_NAME)
        if (!f.isFile) return ScrcpyProfile()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            ScrcpyProfile(
                videoBitRate = o.optString("videoBitRate", ""),
                maxFps = o.optInt("maxFps", 0).coerceIn(0, 240),
                maxSize = o.optInt("maxSize", 0).coerceIn(0, 4096),
                turnScreenOff = o.optBoolean("turnScreenOff", false),
                stayAwake = o.optBoolean("stayAwake", false),
                noAudio = o.optBoolean("noAudio", false),
                fallbackPort = o.optInt("fallbackPort", 0).coerceIn(0, 65535)
            )
        } catch (_: Exception) { ScrcpyProfile() }
    }

    fun save(profile: ScrcpyProfile) {
        try {
            val o = JSONObject().apply {
                put("videoBitRate", profile.videoBitRate)
                put("maxFps", profile.maxFps)
                put("maxSize", profile.maxSize)
                put("turnScreenOff", profile.turnScreenOff)
                put("stayAwake", profile.stayAwake)
                put("noAudio", profile.noAudio)
                put("fallbackPort", profile.fallbackPort)
            }
            File(DesktopPaths.configDir(), FILE_NAME).writeText(o.toString(2), Charsets.UTF_8)
        } catch (_: Exception) { }
    }
}

/** 按设备 IP 记住最后一次成功连接的 adb 端口，mDNS 发现失败时回退到它。 */
object ScrcpyPortStore {
    private const val FILE_NAME = "scrcpy_ports.json"

    fun load(): Map<String, Int> {
        val f = File(DesktopPaths.configDir(), FILE_NAME)
        if (!f.isFile) return emptyMap()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            o.keys().asSequence().associate { key -> key to o.optInt(key, 0) }
                .filterValues { it in 1..65535 }
        } catch (_: Exception) { emptyMap() }
    }

    fun remember(ip: String, port: Int) {
        if (ip.isBlank() || port !in 1..65535) return
        val f = File(DesktopPaths.configDir(), FILE_NAME)
        try {
            val o = if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
            o.put(ip, port)
            f.writeText(o.toString(2), Charsets.UTF_8)
        } catch (_: Exception) { }
    }
}
