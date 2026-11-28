package net.xinkong.furagent.desktop.ui

import androidx.compose.runtime.Composable
import net.xinkong.furagent.shared.data.Workflow
import net.xinkong.furagent.shared.ui.WorkflowEditorSkeleton
import net.xinkong.furagent.shared.ui.WorkflowEditorTheme

/**
 * 工作流编辑器（桌面端）。
 *
 * 完整交互骨架在 shared.ui.WorkflowEditorSkeleton；本文件只注入平台差异：
 * 字段配色、圆角 token、图标尺寸、工具注册表、滚动容器与 id 生成。
 */
@Composable
fun WorkflowEditorDialog(
    initial: Workflow?,
    onDismiss: () -> Unit,
    onSave: (Workflow) -> Unit
) = WorkflowEditorSkeleton(
    initial = initial,
    onDismiss = onDismiss,
    onSave = onSave,
    theme = desktopWorkflowEditorTheme()
)
