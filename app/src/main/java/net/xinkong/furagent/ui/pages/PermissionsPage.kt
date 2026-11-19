package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.system.PermissionChecker
import net.xinkong.furagent.system.PermissionItem
import net.xinkong.furagent.system.ShizukuHelper
import net.xinkong.furagent.system.notifyToast
import net.xinkong.furagent.ui.*
import net.xinkong.furagent.ui.theme.AppRadius

/**
 * 权限管理 —— 整屏页面。
 *
 * UI 统一约定
 *   - 卡片统一 PocoCard
 *   - 页背景 glassPageBg() + 顶部 GlassSheen
 *   - 已授权绿 / 待授权走 colorScheme.error
 */
@Composable
fun PermissionsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshKey by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissions = remember(refreshKey) { PermissionChecker.checkAll(context) }
    val allGranted = permissions.all { it.granted }
    ApplyBackgroundBlur(true)

    Scaffold(
        topBar = {
            PocoPageTopBar(
                title = net.xinkong.furagent.shared.i18n.Localization.t("ui.permissions"),
                subtitle = if (allGranted) net.xinkong.furagent.shared.i18n.Localization.t("ui.all_permissions_ready")
                    else "${permissions.count { !it.granted }} 项待授权",
                onBack = onBack
            )
        },
        containerColor = glassPageBg(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            GlassSheen(
                modifier = Modifier.align(Alignment.TopCenter),
                height = 100.dp,
                alpha = 0.06f
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    PocoCard {
                        Column {
                            permissions.forEachIndexed { index, p ->
                                PermissionRow(p) {
                                    if (p.key == "shizuku") {
                                        scope.launch {
                                            if (ShizukuHelper.isAvailable()) {
                                                val ok = ShizukuHelper.requestPermission()
                                                refreshKey++
                                                notifyToast(
                                                    context,
                                                    if (ok) net.xinkong.furagent.shared.i18n.Localization.t("ui.authorized") else net.xinkong.furagent.shared.i18n.Localization.t("ui.authorization_incomplete")
                                                )
                                            } else p.onOpenSettings(context)
                                        }
                                    } else p.onOpenSettings(context)
                                }
                                if (index != permissions.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(start = 56.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }
                    }
                }
                item {
                    PocoCard {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_start_management"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                net.xinkong.furagent.shared.i18n.Localization.t("ui.xiaomi_huawei_oppo_etc_require_manual_auto_start_permission"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = { PermissionChecker.openAutoStartSettings(context) },
                                shape = RoundedCornerShape(AppRadius.MD_MINUS),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                    contentColor = MaterialTheme.colorScheme.primary
                                )
                            ) { Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.open_app_details"), fontWeight = FontWeight.Medium) }
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

// 权限行

@Composable
private fun PermissionRow(item: PermissionItem, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (item.granted) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (item.granted) SuccessColor() else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                item.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Text(
                item.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(8.dp))
        if (item.granted) {
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.authorized"),
                style = MaterialTheme.typography.labelMedium,
                color = SuccessColor(),
                fontWeight = FontWeight.Medium
            )
        } else {
            TextButton(
                onClick = onOpen,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    net.xinkong.furagent.shared.i18n.Localization.t("ui.authorize"),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}