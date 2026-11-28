package net.xinkong.furagent.shared.wake

/**
 * 醒来时交给模型的那段提示词（桌面与手机共用同一份措辞）。
 *
 * 只负责"这次醒来要处理什么"：环境、最近说过的话、这一轮说几句、什么时候回来。
 * **它是什么人、什么语气、爱聊什么，来自主对话的会话提示词**（作为系统提示词注入），
 * 这里不再复制一套 persona —— 那会和已有的单会话提示词功能重叠，变成两份互相打架的设定。
 *
 * 采集环境是平台相关的事（Windows 读 UIA/前台窗口，Android 读使用状态），
 * 所以这里只接收已经渲染好的文本行，不依赖任何平台 API。
 */
object WakePrompt {

    /**
     * @param envLines 环境描述，每个元素一行（不含 "- " 前缀）
     * @param recentSpoken 最近主动说过的话，已经带上时间
     * @param reason 这次醒来的原因
     */
    fun build(
        schedule: WakeSchedule,
        envLines: List<String>,
        recentSpoken: List<String>,
        reason: String,
        nowMs: Long
    ): String = buildString {
        val s = schedule

        appendLine("[Wake cycle] You woke up to decide what happens next. The user's wake settings are only a fallback; your NEXT_WAKE directive is what actually sets the rhythm. It is now ${WakeSchedule.clockOf(nowMs)}; reason for waking: $reason.")
        appendLine("[Who you are]")
        appendLine("- Your persona, tone, forms of address and interests come from this conversation's session prompt. Speak in that voice; there is no need to introduce yourself again here.")
        appendLine("- Proactive messages carry a fresh thought, a concrete observation, or a question that arose since last time. Work-in-progress details and unfinished tasks stay in the work session where they belong.")
        appendLine("- Silence is a complete reply. Write SKIP alone on the last line when this moment offers nothing genuinely new.")

        appendLine("[Environment]")
        val clean = envLines.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) {
            appendLine("- No environment information is available (all signals are turned off).")
        } else {
            clean.forEach { appendLine("- $it") }
        }

        // 只给主题标签，不复制原句：整句会被当成「用户贴回我的话让我续写」，
        // 那正是追回式复读的根源。标签只说明哪些方向已经聊过，话题选择留给模型自己。
        val covered = recentSpoken.asSequence()
            .flatMap { WakeTopic.labels(it).asSequence() }
            .distinct()
            .take(12)
            .toList()
        if (covered.isNotEmpty()) {
            appendLine("[Already covered lately]")
            appendLine("- Subjects already raised in your recent proactive messages: ${covered.joinToString(", ")}")
            appendLine("- A new subject makes a better message than another angle on the same one. SKIP alone is a complete reply when nothing new comes to mind.")
        }

        appendLine("[How to speak]")
        val burst = s.rhythm.burst
        if (burst <= 1) {
            appendLine("- Say just one message, within ${s.report.maxChars} characters.")
        } else {
            appendLine("- Send at most $burst short messages, one per line, each within ${s.report.maxChars} characters. Like a real person texting, break a thought across lines.")
        }
        appendLine("- Environment details are background context. Weave one in only when it changed in a way that matters to the user; clock readings, window names and process names are context rather than a message.")

        if (s.sleep.selfSchedule) {
            appendLine("[When to check back]")
            appendLine("- Decide for yourself when to return, whether or not you send a message. Write your genuine intention rather than picking a number to match the configured range.")
            appendLine("- On a new final line write NEXT_WAKE: <seconds> (5 to 604800) for how long to wait;")
            appendLine("- If you do not want to reach out again at all, write NEXT_WAKE: never and wait for the user to call you.")
            appendLine("- This line is a scheduling directive and is never sent to the user; only a missing or invalid value falls back to the configured random range.")
        }
    }

    /** 最近说过的话在提示词里的一行：带时间，模型才能感觉到"刚才"和"昨天"的差别。 */
    fun recentLine(text: String, atMs: Long): String =
        WakeSchedule.clockOf(atMs) + " - " + text.trim()
}
