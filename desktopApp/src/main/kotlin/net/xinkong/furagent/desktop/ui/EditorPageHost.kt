package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import net.xinkong.furagent.shared.ui.FurPaneTransition

/**
 * 编辑页导航：编辑类界面是 FurAgent 主内容区里的一个常规页面，不是覆盖窗口。
 * 侧栏始终可见，Esc / 返回箭头 / 切换页面都能离开。
 */
object EditorPageBus {
    data class Page(
        val title: String,
        val onClose: () -> Unit,
        val content: @Composable ColumnScope.() -> Unit,
        val actions: @Composable RowScope.() -> Unit
    )

    var current by mutableStateOf<Page?>(null)
        private set

    fun open(page: Page) { current = page }

    fun close() {
        val page = current ?: return
        current = null
        page.onClose()
    }

    /** 调用方自己关掉页面时把注册清掉；onDismiss lambda 每次重组都会重建，不能按引用比对。 */
    /** 清注册并执行调用方的关闭回调，保证页面状态与导航状态一起收尾。 */
    fun closeWith(action: () -> Unit) {
        current = null
        action()
    }

    /** 兜底清理：只在调用方彻底消失且没有走 close 时使用。 */
    fun clear() { current = null }
}

/**
 * 放在主内容区最上层：保持底层页面在组合里，编辑页状态不会因切换而丢。
 * 进入/退出走统一的页面过渡，退出期间保留最后一页内容避免闪空白。
 */
@Composable
fun EditorPageHost() {
    val page = EditorPageBus.current ?: return
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }

    FurPaneTransition(visible = entered, modifier = Modifier.fillMaxSize()) {
        ContentPageScaffold(
            title = page.title,
            onBack = { EditorPageBus.close() },
            content = page.content,
            bottomActions = page.actions
        )
    }
}
