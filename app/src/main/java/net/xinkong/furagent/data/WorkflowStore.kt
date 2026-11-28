package net.xinkong.furagent.data

import android.content.Context
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.data.Workflow
import net.xinkong.furagent.shared.data.WorkflowStoreCore
import java.io.File

/** 工作流存取：共享内核在 [WorkflowStoreCore]，这里只提供文件位置与日志通道。 */
object WorkflowStore {
    private const val FILE_NAME = "workflows.json"

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)
    private fun log(tag: String, msg: String) { AgentLogger.log(tag, msg) }

    fun list(context: Context): List<Workflow> = WorkflowStoreCore.list(file(context), ::log)

    fun find(context: Context, nameOrId: String): Workflow? =
        WorkflowStoreCore.find(list(context), nameOrId)

    fun save(context: Context, workflow: Workflow) =
        WorkflowStoreCore.save(file(context), workflow, ::log)

    fun delete(context: Context, id: String) =
        WorkflowStoreCore.delete(file(context), id, ::log)

    fun substitute(template: String, vars: Map<String, String>): String =
        WorkflowStoreCore.substitute(template, vars)
}
