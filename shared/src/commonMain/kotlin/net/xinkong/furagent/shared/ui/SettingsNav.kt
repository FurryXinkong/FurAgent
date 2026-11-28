package net.xinkong.furagent.shared.ui

import androidx.compose.ui.graphics.vector.ImageVector
import net.xinkong.furagent.shared.icons.Icons

/**
 * 设置页分组导航的单一真相源。
 *
 * 背景：设置项原本按「全部平铺」呈现（桌面 14 组、手机 9 组），用户进来要滚动很久，
 * 且运维项与常用项同级，是典型的 AI 感来源。市场认可的设置页（macOS 系统设置、
 * Linear、Notion）都是「分组导航 + 只显示当前组」。
 *
 * 这里只定义「哪些设置组属于哪个导航分组」，双端各自负责渲染导航控件与过滤条件。
 * 分组 key 使用 ASCII 稳定标识符，标题走 i18n key，符合项目约定。
 */
object SettingsNav {

    data class Section(
        /** 导航分组标识，用于状态保存与选中判断 */
        val key: String,
        /** i18n key，渲染时由 Localization.t 转换 */
        val titleKey: String,
        /** 左侧导航图标，双端共用同一份映射 */
        val icon: ImageVector,
        /** 归属该导航分组的设置组 key 集合（桌面/手机可各自只用到其中一部分） */
        val members: Set<String>
    )

    val sections: List<Section> = listOf(
        Section(
            key = "basics",
            titleKey = "ui.settings_group_basics",
            icon = Icons.Default.Tune,
            members = setOf("appearance", "files", "env", "storage", "service")
        ),
        Section(
            key = "intelligence",
            titleKey = "ui.settings_group_intelligence",
            icon = Icons.Default.Psychology,
            members = setOf("model", "agent", "image", "workflow", "new_features")
        ),
        Section(
            key = "privacy",
            titleKey = "ui.settings_group_privacy",
            icon = Icons.Default.Build,
            members = setOf("security", "notification", "backup")
        ),
        Section(
            key = "system",
            titleKey = "ui.settings_group_system",
            icon = Icons.Default.Info,
            members = setOf("about", "advanced")
        )
    )

    /** 设置组 key → 所属导航分组 key；未登记的设置组返回 null（保持原有显示行为） */
    fun sectionOf(groupKey: String): String? = sections.firstOrNull { groupKey in it.members }?.key
}
