package net.xinkong.furagent.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * 安卓剪贴板统一入口。
 *
 * 项目里过去有 9 处各自 new ClipboardManager + setPrimaryClip，
 * 逻辑相同却散落各处（新增功能时又很容易再抄一遍）。
 * 新代码统一走这里；旧调用点可逐步迁移。
 */
object AndroidClipboard {
    fun copy(context: Context, text: String, label: String = "FurAgent"): Boolean = try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: Exception) {
        false
    }
}
