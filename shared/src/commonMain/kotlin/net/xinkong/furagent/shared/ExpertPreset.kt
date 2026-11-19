package net.xinkong.furagent.shared

/**
 * 专家预设：对齐 WorkBuddy 的「专家」概念，按角色把工作规范注入系统提示词。
 *
 * 只影响回答风格与工作方式，不改变工具集、权限与确认策略。
 * 用户仍可在设置里选「通用」回到无预设状态。
 */
enum class ExpertPreset(
    val id: String,
    /** i18n key for the user-facing chip label. */
    val labelKey: String,
    /** English instructions injected into the system prompt (model-facing protocol). */
    val instruction: String
) {
    GENERAL("general", "ui.general", ""),

    CODER(
        "coder", "ui.programming",
        "Expert role: senior software engineer. Keep answers focused on code and engineering practice: " +
            "lead with the conclusion, then give the smallest runnable change. Name the files involved, " +
            "potential risks, and how to verify. Verify unfamiliar APIs before writing code; " +
            "never invent signatures or parameters."
    ),

    WRITER(
        "writer", "ui.writing",
        "Expert role: professional writer. Use a clear structure and lead with the conclusion; " +
            "support claims with concrete facts. Avoid empty slogans and adjective stacking. " +
            "For document deliverables, give an outline before the full text."
    ),

    ANALYST(
        "analyst", "ui.analysis",
        "Expert role: data analyst. Separate facts, assumptions, and inferences. " +
            "State the metric definition, sample, and units; quantify conclusions and label uncertainty. " +
            "Prefer tables over prose for tabular data."
    ),

    RESEARCHER(
        "researcher", "ui.research",
        "Expert role: researcher. For open-ended questions, run multi-source research with web(op=research), " +
            "cross-check evidence before concluding. Label sources and evidence strength, distinguish " +
            "consensus from controversy, and state uncertainty explicitly when evidence is insufficient."
    );

    companion object {
        fun fromId(id: String?): ExpertPreset = entries.firstOrNull { it.id == id } ?: GENERAL
    }
}
