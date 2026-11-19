package net.xinkong.furagent.shared.playbook

import java.io.File

/**
 * 经验提炼器（R5）。
 *
 * 定位：Diary 记「昨天发生了什么」，Playbook 记「下次遇到类似事该怎么做」。
 * 当前 Playbook 采集只走 PathRecorder（运行时工具序列），门槛高（单步成功不记、
 * 连续 3 次才固化），导致真实使用中长期为 0。
 *
 * 本对象补上「从工作日记提炼可复用经验」的通道，但严格遵守：
 * - 提炼出的候选**不自动写入 Playbook**——需要人工确认（评审要求确认机制）；
 * - 只从日记里的「已完成/结论/下一步」等事实句提炼，不从推测句提炼；
 * - 提供启用状态诊断，让 UI 能明确标注「尚未启用/无数据」，而不是让用户误以为在工作。
 */
object ExperienceMiner {

    data class Candidate(
        val intent: String,
        val steps: List<String>,
        val sourceDiary: String,
        val reason: String,
    )

    data class Status(
        val enabled: Boolean,
        val playbookCount: Int,
        val workflowCount: Int,
        val message: String,
    )

    /** 只有含「可复用方法」信号的日记句才提炼。 */
    private val METHOD_CUES = listOf("已完成", "结论", "下一步", "解决", "方法", "流程", "步骤", "验证")

    /**
     * 从日记文本提炼经验候选。纯函数，不写任何文件。
     */
    fun mine(diaryText: String, sourceName: String): List<Candidate> {
        val out = mutableListOf<Candidate>()
        diaryText.lines()
            .map { it.trim().removePrefix("-").trim() }
            .filter { it.length in 8..160 }
            .forEach { line ->
                if (!METHOD_CUES.any { line.contains(it) }) return@forEach
                // 推测句不提炼（复用 SummaryGuard 的精神，但此处不依赖它）
                if (listOf("可能", "似乎", "大概").any { line.contains(it) }) return@forEach
                val steps = line.split(Regex("[；;，,]"))
                    .map { it.trim() }
                    .filter { it.length in 2..40 }
                    .take(6)
                if (steps.size < 2) return@forEach
                out += Candidate(
                    intent = line.take(80),
                    steps = steps,
                    sourceDiary = sourceName,
                    reason = "来自日记的可复用方法句",
                )
            }
        return out.take(10)
    }

    /**
     * 把一个已确认的候选转成 Playbook 可落的 Step 列表。
     * 注意：这里只生成参数，真正的写入由调用方（用户确认后）调 Playbook.record。
     */
    fun toSteps(c: Candidate): List<Playbook.Step> = c.steps.map {
        Playbook.Step(tool = "经验", digest = it.take(60), ok = true)
    }

    /** 启用状态诊断——供 UI 明确展示，避免「0 条却让用户以为在工作」。 */
    fun status(root: File, enabled: Boolean): Status {
        val playbookCount = Playbook.list(root).size
        val workflowCount = PathSkill.promotedIds(root).size
        val message = when {
            !enabled -> "记忆功能未启用，经验采集与注入均不工作"
            playbookCount == 0 && workflowCount == 0 ->
                "经验库为空：运行时路径需完成一次多步任务才会采集；日记经验需确认后才写入"
            playbookCount == 0 -> "有 $workflowCount 条已固化工作流，暂无候选路径"
            else -> "$playbookCount 条候选路径，$workflowCount 条工作流"
        }
        return Status(enabled, playbookCount, workflowCount, message)
    }
}
