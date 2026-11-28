package net.xinkong.furagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.ui.FurDivider

/**
 * 编辑页导航（手机端）：带表单/编辑的界面是主内容区里的一个常规页面，
 * 不是覆盖在聊天上的模态弹窗。与桌面端 EditorPageBus 同一套语义：
 *   - 侧栏（底栏导航）保留，系统返回键 / 顶栏返回箭头都能退出；
 *   - 内容可滚动，不再受 AlertDialog 宽度与高度限制——截图里
 *     "Custom" 被挤成竖排、滑块与开关挤作一行，根因就是弹窗宽度。
 *
 * 接入方式：PocoAlertDialog(asPage = true) 自动注册到这里，
 * 调用方无需改自己的弹窗代码；纯确认类弹窗保持 asPage=false 不动。
 */
object EditorPageBus {
    data class Page(
        val title: String,
        val onClose: () -> Unit,
        val content: @Composable () -> Unit,
        val actions: @Composable () -> Unit
    )

    var current by mutableStateOf<Page?>(null)
        private set

    fun open(page: Page) { current = page }

    fun close() {
        val page = current ?: return
        current = null
        page.onClose()
    }

    /** 清注册并执行调用方的关闭回调，保证页面状态与导航状态一起收尾。 */
    fun closeWith(action: () -> Unit) {
        current = null
        action()
    }

    /** 兜底清理：调用方彻底消失且没有走 close 时用。 */
    fun clear() { current = null }
}

/**
 * 放在主内容区最上层（优先于普通 AppPage）：编辑页是真实页面分支。
 * 用 PocoPageScaffold 保持与其它功能页一致的状态栏与容器色。
 */
@Composable
fun EditorPageHost() {
    val page = EditorPageBus.current ?: return
    PocoPageScaffold(
        topBar = {
            PocoPageTopBar(
                title = page.title,
                subtitle = Localization.t("common.edit"),
                onBack = { EditorPageBus.close() }
            )
        },
        bottomBar = {
            // 底部操作条：与桌面端 ContentPageScaffold.bottomActions 对齐。
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    page.actions()
                }
            }
            FurDivider()
        }
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            page.content()
        }
    }
}
