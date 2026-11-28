package net.xinkong.furagent.shared.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 全项目统一空状态 —— 双端同一套尺寸与字阶，消除「每页各写一份」的视觉漂移。
 *
 * 「简而美」：图标 48dp、标题 15sp Medium、说明 12sp，三段式、留白克制。
 * 手机 PocoEmptyState 与桌面 Memory/Mcp/Skill 空状态均委托到此处。
 */
@Composable
fun FurEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
    iconSize: Dp = 48.dp,
    subtitleLineHeight: TextUnit = 18.sp
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 40.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = muted,
                modifier = Modifier.size(iconSize)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                title,
                fontSize = Type.TitleS,
                fontWeight = FontWeight.Medium,
                color = muted,
                textAlign = TextAlign.Center
            )
            if (subtitle != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    subtitle,
                    fontSize = FurUi.BodyText,
                    lineHeight = subtitleLineHeight,
                    color = muted.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center
                )
            }
            if (action != null) {
                Spacer(Modifier.height(16.dp))
                action()
            }
        }
    }
}
