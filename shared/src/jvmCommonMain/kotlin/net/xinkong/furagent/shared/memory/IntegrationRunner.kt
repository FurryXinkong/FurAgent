package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.knowledge.DocConsolidator
import net.xinkong.furagent.shared.knowledge.KnowledgeAdmin
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.profile.UserProfile
import net.xinkong.furagent.shared.util.OneShotConfig
import java.io.File

/**
 * 整合编排：把「记忆整合 / 知识库语义整合 / 画像重建」串成一次操作。
 *
 * 双端 UI 只负责渲染选项与进度，业务流程集中在这里，避免出现
 * 「手机端整合了记忆却忘了知识库」这类分叉。审计固定为激进档，只写盘一次。
 */
object IntegrationRunner {

    data class Options(
        val memory: Boolean = true,
        val knowledge: Boolean = true,
        val profile: Boolean = true,
        val purgeGarbage: Boolean = true,
    )

    suspend fun run(
        root: File,
        cfg: OneShotConfig?,
        options: Options,
        phase: (IntegrationStore.Phase) -> Unit = {},
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): MemoryConsolidator.FullResult {
        if (cfg == null || !cfg.usable) {
            return MemoryConsolidator.FullResult(
                ok = false,
                detail = Localization.t("ui.no_model_configured_please_set_an_api_key_in_settings_first")
            )
        }

        val sections = mutableListOf<String>()
        var lastResult = MemoryConsolidator.FullResult(ok = true)
        var backupPath = ""
        var decisions = emptyList<MemoryConsolidator.Decision>()
        var totalKept = 0
        var totalRewritten = 0
        var totalDiscarded = 0

        if (options.memory) {
            phase(IntegrationStore.Phase.AUDITING)
            lastResult = MemoryConsolidator.executeFull(
                root, cfg,
                MemoryConsolidator.IntegrationOptions(
                    scope = setOf(MemoryConsolidator.Scope.MEMORY),
                    purgeGarbage = options.purgeGarbage,
                ),
                onProgress = progress,
            )
            decisions = lastResult.decisions
            backupPath = lastResult.backupPath
            totalKept += lastResult.kept
            totalRewritten += lastResult.rewritten
            totalDiscarded += lastResult.discarded
            sections += lastResult.detail
        }

        if (options.knowledge) {
            phase(IntegrationStore.Phase.DOCS)
            val docResult = DocConsolidator.audit(root, cfg, DocConsolidator.Options(), onProgress = progress)
            sections += docResult.detail
            if (docResult.backupPath.isNotBlank() && backupPath.isBlank()) backupPath = docResult.backupPath
        }

        if (options.profile) {
            phase(IntegrationStore.Phase.PROFILE)
            sections += Localization.t("ui.integration_rebuilding_profile") + "\n" +
                    KnowledgeAdmin.refreshProfile(root, cfg, force = true)
        }

        val header = "整合完成 · 范围：${scopeLabel(options)}"

        return lastResult.copy(
            ok = true,
            kept = totalKept,
            rewritten = totalRewritten,
            discarded = totalDiscarded,
            decisions = decisions,
            backupPath = backupPath,
            detail = listOf(header, sections.joinToString("\n\n")).joinToString("\n\n"),
        )
    }

    private fun scopeLabel(o: Options): String = buildList {
        if (o.memory) add("记忆")
        if (o.knowledge) add("知识库")
        if (o.profile) add("画像")
    }.joinToString(" + ").ifBlank { "无" }
}
