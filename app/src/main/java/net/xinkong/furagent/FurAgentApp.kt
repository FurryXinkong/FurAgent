package net.xinkong.furagent

import android.app.Application

/**
 * 进程启动时注入 i18n 资源读取器。
 * shared 的 composeResources/files 在 com.android.kotlin.multiplatform.library 下
 * 不会进 APK，语言包由 gradle 同步到 app/src/main/assets/i18n，这里从 assets 读。
 */
class FurAgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        net.xinkong.furagent.shared.i18n.Localization.setResourceReader { path ->
            try { assets.open(path).use { it.readBytes() } }
            catch (e: Exception) { null }
        }
    }
}
