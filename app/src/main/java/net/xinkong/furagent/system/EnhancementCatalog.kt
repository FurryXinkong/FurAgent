package net.xinkong.furagent.system

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import net.xinkong.furagent.core.AgentLogger

/**
 * 增强组件目录。
 *
 * ## 为什么这里只有链接，没有一个 APK
 *
 * FurAgent 需要 Shizuku 和 Termux 才能发挥完整能力，但**绝不打包、不镜像、
 * 不转分发**这两个软件。原因不是技术问题，是社区规则：
 *
 *  - Termux 官方明确要求分发必须走 F-Droid / GitHub Release 这两个渠道，
 *    自行重打包会破坏签名链，导致用户无法升级、插件无法互通。社区对
 *    「把别人的 APK 塞进自己应用里再发出去」这种做法是明确反对的。
 *  - Shizuku 是 Apache-2.0，法律上允许再分发，但同样没理由由我们托管：
 *    用户从官方渠道装的版本才能收到安全更新，我们也省掉「分发过期版本」
 *    这个必然会出事的责任。
 *
 * 所以这里做的只有三件事：
 *  1. 把**官方渠道**列清楚（含最新发行页）；
 *  2. 检测本机安装状态，告诉用户还差哪一步；
 *  3. 一键跳转到官方页面，让用户自己决定装不装、装哪个版本。
 *
 * 这既满足开源协议，也符合社区默认规则 —— 我们是「指路」，不是「代发」。
 */
object EnhancementCatalog {

    data class Channel(
        val label: String,
        val url: String,
        val note: String = "",
        val recommended: Boolean = false,
    )

    data class Component(
        val id: String,
        val name: String,
        /** 一句话说明它给 FurAgent 带来什么 */
        val summary: String,
        /** 没有它会怎样 */
        val missingImpact: String,
        val license: String,
        val repoUrl: String,
        val channels: List<Channel>,
        /** 需要特别提醒用户的坑 */
        val caution: String = "",
    )

    val SHIZUKU = Component(
        id = "shizuku",
        name = "Shizuku",
        summary = net.xinkong.furagent.shared.i18n.Localization.t("ui.lets_furagent_run_shell_commands_read_system"),
        missingImpact = net.xinkong.furagent.shared.i18n.Localization.t("ui.without_it_execute_shell_and_some_system_leve"),
        license = "Apache License 2.0",
        repoUrl = "https://github.com/RikkaApps/Shizuku",
        channels = listOf(
            Channel(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.latest_github_release"),
                url = "https://github.com/RikkaApps/Shizuku/releases/latest",
                note = net.xinkong.furagent.shared.i18n.Localization.t("ui.open_to_download_the_latest_release_apk_and_i"),
                recommended = true,
            ),
            Channel(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.official_website"),
                url = "https://shizuku.rikka.app/download/",
                note = net.xinkong.furagent.shared.i18n.Localization.t("ui.includes_install_and_launch_instructions_wire"),
            ),
        ),
        caution = net.xinkong.furagent.shared.i18n.Localization.t("ui.after_installing_shizuku_you_must_start_the_s") +
                "或每次重启后用 adb / root 拉起。不启动时 FurAgent 会提示服务未运行。",
    )

    val TERMUX = Component(
        id = "termux",
        name = "Termux",
        summary = net.xinkong.furagent.shared.i18n.Localization.t("ui.gives_furagent_a_full_linux_userland_python_f") +
                "由 Termux 在自己的环境里执行，FurAgent 只负责下指令和收结果。",
        missingImpact = net.xinkong.furagent.shared.i18n.Localization.t("ui.without_it_only_the_built_in_python_runtime_i"),
        license = "GPL-3.0（以官方仓库 LICENSE 为准）",
        repoUrl = "https://github.com/termux/termux-app",
        channels = listOf(
            Channel(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.f_droid_officially_recommended"),
                url = "https://f-droid.org/packages/com.termux/",
                note = net.xinkong.furagent.shared.i18n.Localization.t("ui.official_main_channel_with_continuous_updates"),
                recommended = true,
            ),
            Channel(
                label = net.xinkong.furagent.shared.i18n.Localization.t("ui.latest_github_release"),
                url = "https://github.com/termux/termux-app/releases/latest",
                note = net.xinkong.furagent.shared.i18n.Localization.t("ui.pick_the_universal_apk_or_the_one_for_your_ar"),
            ),
        ),
        caution = net.xinkong.furagent.shared.i18n.Localization.t("ui.do_not_install_termux_from_google_play_that_v") +
                "签名与 F-Droid / GitHub 版不同，装错版本会装不上插件、也收不到更新。",
    )

    val all: List<Component> = listOf(SHIZUKU, TERMUX)

    fun byId(id: String): Component? = all.firstOrNull { it.id == id }

    /**
     * 用系统浏览器打开官方页面。
     *
     * 走 `ACTION_VIEW` 而不是内置 WebView：用户需要在浏览器里完成下载、
     * 跳转到应用商店或文件管理器，内置 WebView 反而挡住这些动作。
     */
    fun open(context: Context, url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            AgentLogger.log("ERR", "没有可打开链接的应用：$url")
            false
        } catch (e: Exception) {
            AgentLogger.log("ERR", "打开链接失败：${e.message}")
            false
        }
    }

    /** 合规声明，UI 与 README 共用同一份措辞，避免两边说法不一致。 */
    const val DISTRIBUTION_NOTICE: String =
        "FurAgent 不打包、不镜像、不转分发 Shizuku 与 Termux。" +
                "本页只提供官方发布渠道的链接，安装与更新由用户通过官方渠道完成，" +
                "以便持续获得安全更新并遵守各自的开源协议。"
}
