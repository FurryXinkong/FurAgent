package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.desktop.tools.DesktopTools
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.WorkflowEditorTheme
import java.util.UUID

/** 统一 OutlinedTextField 配色（与 GlassTextField 同色板）。 */
@Composable
private fun workflowDialogFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = CardColor(),
    unfocusedContainerColor = CardColor(),
    focusedBorderColor = AccentColor(),
    unfocusedBorderColor = BorderColor(),
    cursorColor = AccentColor(),
    focusedTextColor = TextPrimary(),
    unfocusedTextColor = TextPrimary()
)

/** 桌面端工作流编辑器注入点。滚动容器用 ScrollableColumn，避免桌面滚动条与 LazyColumn 冲突。 */
@Composable
fun desktopWorkflowEditorTheme(): WorkflowEditorTheme = WorkflowEditorTheme(
    fieldColors = { workflowDialogFieldColors() },
    fieldShape = RoundedCornerShape(Radius.SM),
    chipShape = RoundedCornerShape(Radius.SM),
    paramFieldShape = RoundedCornerShape(Radius.SM),
    branchButtonSize = 28.dp,
    branchArrowSize = 14.dp,
    toolDisplayName = { DesktopTools.displayName(it) },
    allToolNames = { DesktopTools.allToolNames() },
    newId = { UUID.randomUUID().toString() },
    stepList = { steps, stepContent, addContent ->
        ScrollableColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            steps.forEachIndexed { idx, step -> stepContent(idx, step) }
            addContent()
        }
    }
)
