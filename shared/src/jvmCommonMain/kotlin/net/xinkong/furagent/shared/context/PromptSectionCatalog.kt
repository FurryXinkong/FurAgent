package net.xinkong.furagent.shared.context

/**
 * System Prompt 注入块清单（唯一真相源）。
 *
 * 为什么需要它：
 *   两端 Agent 各自手写 13+ 段拼接，顺序、条件、命名都在代码里散着。
 *   想回答「到底注入了哪些块、哪端多哪端少、哪些块可以条件化」必须读两遍源码。
 *   这是 PromptBudgetAnalyzer 的输入契约，也是 S1 Context Composer 的模块清单。
 *
 * 本文件**只描述，不执行**：
 *   S0 阶段不改动任何 Agent 主循环，两端仍按原方式拼装。
 *   清单用于测量与一致性检查；S1 才由 Composer 按此清单生成 prompt。
 *
 * 维护要求：新增/删除注入块必须同步本清单，否则一致性测试会报未登记的块。
 */
object PromptSectionCatalog {

    enum class Category {
        /** 永久常驻：核心行为规则、安全约束、记忆使用原则。 */
        PERMANENT,
        /** 条件注入：功能启用或任务类型匹配时才需要。 */
        CONDITIONAL,
        /** 动态注入：按当前任务与 token 预算生成。 */
        DYNAMIC,
    }

    enum class Platform { ANDROID, DESKTOP }

    data class Section(
        val id: String,
        val title: String,
        val category: Category,
        val platforms: Set<Platform>,
        val order: Int,
        /** 注入条件的人类可读描述，用于审计。 */
        val condition: String,
    )

    /** 按 order 升序，与两端拼装顺序对齐。 */
    val SECTIONS: List<Section> = listOf(
        Section(
            "core_system", "核心系统提示词", Category.PERMANENT,
            setOf(Platform.ANDROID, Platform.DESKTOP), 10, "始终注入"
        ),
        Section(
            "user_custom", "用户附加指令", Category.PERMANENT,
            setOf(Platform.ANDROID, Platform.DESKTOP), 20, "用户配置了自定义提示词"
        ),
        Section(
            "session_instruction", "本会话专用指令", Category.PERMANENT,
            setOf(Platform.ANDROID, Platform.DESKTOP), 30, "会话提供了专用指令"
        ),
        Section(
            "memory_fragments", "记忆碎片", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 40, "enableMemory 且有 always 模式记忆"
        ),
        Section(
            "kb_docs", "知识库资料命中", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 50, "enableMemory 且检索到资料"
        ),
        Section(
            "stable_identity", "稳定画像", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 60, "enableMemory 且画像已生成"
        ),
        Section(
            "memory_digest", "记忆地图", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 70, "enableMemory 且地图已生成"
        ),
        Section(
            "project_context", "当前项目上下文", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 80, "enableMemory 且有项目线索"
        ),
        Section(
            "known_paths", "已知执行路径", Category.DYNAMIC,
            setOf(Platform.ANDROID, Platform.DESKTOP), 90, "enableMemory 且意图匹配到路径"
        ),
        Section(
            "plan_protocol", "任务清单协议", Category.CONDITIONAL,
            setOf(Platform.ANDROID, Platform.DESKTOP), 100, "当前工作模式允许工具调用"
        ),
        Section(
            "mcp_management", "MCP 服务器管理", Category.CONDITIONAL,
            setOf(Platform.ANDROID, Platform.DESKTOP), 110, "当前工作模式允许工具调用（与 plan_protocol 同步注入）"
        ),
        Section(
            "config_sync", "双端配置同步", Category.CONDITIONAL,
            setOf(Platform.ANDROID, Platform.DESKTOP), 120, "config_sync 工具未禁用"
        ),
        Section(
            "kb_search_guidance", "知识库检索指引", Category.CONDITIONAL,
            setOf(Platform.ANDROID, Platform.DESKTOP), 130, "kb_search 工具未禁用"
        ),
        Section(
            "profile_usage", "用户画像使用说明", Category.PERMANENT,
            setOf(Platform.ANDROID, Platform.DESKTOP), 140, "enableMemory"
        ),
        Section(
            "phone_ui", "手机屏幕操作协议", Category.CONDITIONAL,
            setOf(Platform.ANDROID), 150, "ui 工具未禁用"
        ),
        Section(
            "diary_protocol", "工作日记协议与近期日记", Category.CONDITIONAL,
            setOf(Platform.ANDROID, Platform.DESKTOP), 155, "diary 工具未禁用"
        ),
    ).sortedBy { it.order }

    val IDS: Set<String> = SECTIONS.map { it.id }.toSet()

    fun of(id: String): Section? = SECTIONS.firstOrNull { it.id == id }

    fun forPlatform(platform: Platform): List<Section> =
        SECTIONS.filter { platform in it.platforms }

    /** 两端都有的块，用于一致性对比。 */
    fun shared(): List<Section> = SECTIONS.filter {
        it.platforms == setOf(Platform.ANDROID, Platform.DESKTOP)
    }
}
