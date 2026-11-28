package net.xinkong.furagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.shared.data.WorkflowStep
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.WorkflowEditorTheme
import net.xinkong.furagent.tools.ToolRegistry
import java.util.UUID

/** 移动端工作流编辑器注入点。滚动容器用 LazyColumn，步骤多时按需组合。 */
@Composable
fun mobileWorkflowEditorTheme(): WorkflowEditorTheme = WorkflowEditorTheme(
    fieldColors = { pocoFieldColors() },
    fieldShape = RoundedCornerShape(Radius.SM_PLUS),
    chipShape = RoundedCornerShape(Radius.SM_PLUS),
    paramFieldShape = RoundedCornerShape(Radius.XS),
    branchButtonSize = 32.dp,
    branchArrowSize = 16.dp,
    toolDisplayName = { ToolRegistry.displayName(it) },
    allToolNames = { ToolRegistry.allToolNames() },
    newId = { UUID.randomUUID().toString() },
    stepList = { steps, stepContent, addContent ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            itemsIndexed(steps) { idx, step -> stepContent(idx, step) }
            item { addContent() }
        }
    }
)
