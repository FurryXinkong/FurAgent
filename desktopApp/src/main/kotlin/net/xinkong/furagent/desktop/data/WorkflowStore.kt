package net.xinkong.furagent.desktop.data

import net.xinkong.furagent.desktop.system.DesktopLogger
import net.xinkong.furagent.shared.data.Workflow
import net.xinkong.furagent.shared.data.WorkflowStoreCore
import java.io.File
import java.util.UUID

/** 工作流存取：共享内核在 [WorkflowStoreCore]，这里只提供文件位置与日志通道。 */
object WorkflowStore {
    private fun file(): File = File(DesktopPaths.stateDir(), "workflows.json")
    private fun log(tag: String, msg: String) { DesktopLogger.warn(tag, msg) }

    fun list(): List<Workflow> = WorkflowStoreCore.list(file(), ::log)

    fun find(nameOrId: String): Workflow? = WorkflowStoreCore.find(list(), nameOrId)

    fun save(workflow: Workflow) = WorkflowStoreCore.save(file(), workflow, ::log)

    fun delete(id: String) = WorkflowStoreCore.delete(file(), id, ::log)

    fun substitute(template: String, vars: Map<String, String>): String =
        WorkflowStoreCore.substitute(template, vars)

    fun newId(): String = UUID.randomUUID().toString()
}
