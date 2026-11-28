package net.xinkong.furagent.shared.superagent

import net.xinkong.furagent.shared.workbench.AgentWorkBoard
import net.xinkong.furagent.shared.workbench.WorkbenchBridge
import java.io.File

/**
 * 条件引擎：轮询触发器，API 返回 true（或 expect 命中）就排一张工作台工单。
 * false 静默，error 记日志，二者都不会唤醒 agent。
 */
class ConditionEngine(
    private val baseDir: File,
    private val config: SuperagentConfig,
    private val registry: ApiRegistry
) {
    data class Evaluation(
        val triggerId: String,
        val met: Boolean,
        val fired: Boolean,
        val error: String = ""
    )

    @Synchronized
    fun evaluateAll(now: Long = System.currentTimeMillis()): List<Evaluation> {
        registry.reloadIfChanged(now)
        if (!config.enabled()) return emptyList()
        val history = AgentWorkBoard.load(baseDir)
        val results = mutableListOf<Evaluation>()
        for (trigger in config.loadTriggers()) {
            if (!trigger.enabled) continue
            // 上次触发时间已经在工单历史里，不需要另写一份运行时状态文件。
            val last = history.asSequence()
                .filter { it.kind == "condition:${trigger.id}" }
                .map { it.createdAt }
                .maxOrNull() ?: 0L
            if (last > 0 && now - last < trigger.cooldownSec * 1000L) continue

            val apiResult = registry.invoke(trigger.api, trigger.args)
            if (!apiResult.ok) {
                results.add(Evaluation(trigger.id, false, false, apiResult.error))
                continue
            }
            val met = matches(trigger.expect, apiResult)
            if (!met) {
                results.add(Evaluation(trigger.id, false, false))
                continue
            }

            val prompt = interpolate(trigger.prompt, apiResult.vars)
            val detail = "Trigger ${trigger.id}: ${apiResult.value.take(300)}"
            val submitted = WorkbenchBridge.submit(baseDir, WorkbenchBridge.Submit(
                source = AgentWorkBoard.SOURCE_TIMER,
                kind = "condition:${trigger.id}",
                title = "Condition ${trigger.id} met",
                detail = detail,
                prompt = prompt,
                fingerprint = AgentWorkBoard.fingerprint(
                    AgentWorkBoard.SOURCE_TIMER, "condition", "${trigger.id}|$now"
                ),
                priority = 5,
                action = trigger.action,
                sessionId = trigger.sessionId
            ))
            results.add(Evaluation(
                trigger.id, true, submitted.queued,
                if (submitted.queued) "" else "work order deduped"
            ))
        }
        return results
    }

    private fun matches(expect: TriggerExpect, result: ApiResult): Boolean = when (expect.op) {
        TriggerExpect.OP_TRUE -> result.boolValue
        TriggerExpect.OP_VAR_EXISTS -> result.vars.containsKey(expect.varName)
        TriggerExpect.OP_VAR_EQ -> result.vars[expect.varName] == expect.value
        TriggerExpect.OP_VAR_CONTAINS -> result.vars[expect.varName]?.contains(expect.value) == true
        TriggerExpect.OP_VAR_MATCHES -> {
            val target = result.vars[expect.varName] ?: ""
            expect.regex.isNotBlank() && Regex(expect.regex).containsMatchIn(target)
        }
        TriggerExpect.OP_VALUE_MATCHES -> {
            expect.regex.isNotBlank() && Regex(expect.regex).containsMatchIn(result.value)
        }
        else -> false
    }
}
