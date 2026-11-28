package net.xinkong.furagent.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 应用唯一 SharedPreferences 文件。
 *
 * 此前 "FurAgentPrefs" 在 16 处硬编码，改文件名时容易漏；
 * 且 SettingsStore / SettingsTools 各自读同样的键，键名同步全靠人工。
 */
object AppPrefs {
    const val FILE_NAME = "FurAgentPrefs"
}

/** 应用唯一 SharedPreferences 实例（顶层扩展，任何 Context 均可调用）。 */
fun Context.appPrefs(): SharedPreferences =
    getSharedPreferences(AppPrefs.FILE_NAME, Context.MODE_PRIVATE)
