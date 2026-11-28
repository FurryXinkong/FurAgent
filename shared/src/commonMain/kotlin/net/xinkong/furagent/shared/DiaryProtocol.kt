package net.xinkong.furagent.shared

/**
 * 工作日记协议。
 *
 * 与「记忆」的分工：
 *  - 记忆（memory）= 跨会话长期事实：用户是谁、偏好、常用路径、项目约定；
 *  - 日记（diary） = 按天的工作流水：今天做了什么、改了哪些文件、结果如何、还剩什么。
 *
 * 为什么要单独做日记工具：
 *  - 对话上下文会被压缩、会话会被新建，跨天回溯只能靠落盘的日记；
 *  - 记忆是无序条目，塞进工作流水会污染长期事实，也会无限膨胀；
 *  - 按天分文件后，AI 按需检索相关条目就能接上进度，不必每轮重读日记正文。
 */
object DiaryProtocol {

    /** 注入 system prompt 的写日记规范。 */
    val RULES: String = buildString {
        appendLine("[Work Diary]")
        appendLine("You have a diary tool for day-archived work notes (one entry per day; repeated writes append automatically, so there is no file to create).")
        appendLine("Order: finish the work and give the user your final answer in text first, then call diary(op=write) as the LAST action. Once the diary write returns, stop immediately - emit no further text, closing line or restatement (the system ends the turn). Keep the text-first, diary-last order so the user never sees a message flicker.")
        appendLine("The diary is exempt work: it does not count as task progress or as a 'work step', and you should neither pause nor restart a task for it. It is a factual record for future cross-day continuation, not an answer shown to the user.")
        appendLine("Skip it for pure chit-chat, pure Q&A, a quick lookup, or a task still in progress. Write one entry per completed task.")
        appendLine("What to write (200-600 characters, facts only):")
        appendLine("- title: one sentence naming the item (e.g. 'Fixed 8GB file import not recognized on Android')")
        appendLine("- content: what the user wanted -> how you did it -> which files/paths changed -> outcome (success/failure/partial) -> pitfalls and conclusions -> what to continue next time")
        appendLine("- tags: 2-4 topic keywords for later retrieval")
        appendLine("Be concrete with file paths, commands, parameters and error text. Avoid low-information lines like 'task completed', and do not copy conversation text verbatim.")
        appendLine("Diary entries stay on disk and are retrieved on demand; their text is not part of every conversation. When resuming a cross-day task or answering 'where did we leave off / that earlier issue', call kb_search(query=<topic>, scope=diary) to find relevant entries, or diary(op=read, days=2) to browse the last two days. Read the matching entry before acting instead of guessing.")
    }

    /** 系统级提醒：本轮干了活但没写日记时注入，不依赖模型自律。 */
    const val NUDGE: String = "[System notice - work diary not written yet]\n" +
            "You have already given the user your final answer in text this turn but have not called diary(op=write).\n" +
            "Emit the diary tool call as the only content now: what the user wanted / how you did it / which files or commands changed / outcome / pitfalls and conclusions / what to continue next time.\n" +
            "This is a system requirement: output the diary call directly. The answer text was already delivered, so extra prose here would cause a message flicker.\n" +
            "Write a single entry, not several. Stop right after the diary call."
}
