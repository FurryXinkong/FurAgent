package net.xinkong.furagent.data

import android.content.Context
import net.xinkong.furagent.core.AgentLogger

/**
 * 双端数据同步设置（手机端）。
 *
 * 去中心化 LWW：手机和电脑互为服务器。连上电脑后自动同步一次，
 * 断网时各用本地数据，重连后再按"谁更新谁胜"合并。
 *
 * 开关存 SharedPreferences，进程重启保持。默认开启——用户要的就是
 * "像一个端"，不需要每次手动点同步。
 */
object SyncSettings {

    private const val PREFS = "furagent_sync"
    private const val KEY_AUTO_ON_CONNECT = "auto_on_connect"
    private const val KEY_LAST_FINGERPRINT = "last_fingerprint"

    @Volatile
    private var initialized = false

    @Volatile
    private var autoOnConnect = true

    fun init(context: Context) {
        if (initialized) return
        try {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            autoOnConnect = p.getBoolean(KEY_AUTO_ON_CONNECT, true)
            initialized = true
        } catch (e: Exception) {
            AgentLogger.log("SYNC", "读取同步设置失败：${e.message}")
        }
    }

    val autoSyncOnConnect: Boolean get() = autoOnConnect

    fun setAutoSyncOnConnect(context: Context, enabled: Boolean) {
        autoOnConnect = enabled
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_ON_CONNECT, enabled).apply()
        } catch (e: Exception) {
            AgentLogger.log("SYNC", "保存同步设置失败：${e.message}")
        }
    }

    /** 上次成功同步后的本机指纹，用于避免同一状态重复同步。 */
    fun lastFingerprint(context: Context): String = try {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_FINGERPRINT, "") ?: ""
    } catch (_: Exception) { "" }

    fun rememberFingerprint(context: Context, fp: String) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_FINGERPRINT, fp).apply()
        } catch (_: Exception) { }
    }
}
