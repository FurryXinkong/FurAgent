package net.xinkong.furagent.ui

import android.app.Activity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import net.xinkong.furagent.shared.icons.Icons
import net.xinkong.furagent.shared.ui.Radius
import net.xinkong.furagent.shared.ui.FurUi
import net.xinkong.furagent.shared.ui.FurDivider
import net.xinkong.furagent.shared.ui.FurSectionTitle
import net.xinkong.furagent.shared.ui.FurEmptyState
import net.xinkong.furagent.shared.ui.furContainerShape
import net.xinkong.furagent.shared.ui.FurLevel
import net.xinkong.furagent.shared.ui.SemanticLevel

// 玻璃色

// 语义状态色统一收口到 shared 的 SemanticLevel。
// 保留同名函数是为了不改动数十处调用点，但色值只有这一处真相源。
// ink 变体用于文字 / 图标：fill 直接当小字颜色时对比度不足。

/** 成功/在线绿（ink）：随明暗取 SemanticLevel 的 INFO ink。 */
@Composable
fun SuccessColor(): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return SemanticLevel.ink(FurLevel.INFO, dark)
}

/** 警告琥珀（ink）：与桌面端 WarningColor 同源。 */
@Composable
fun WarningColor(): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return SemanticLevel.ink(FurLevel.WARN, dark)
}

/** 状态错误红（ink）：与桌面端 ErrorColor 同源。 */
@Composable
fun ErrorColor(): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return SemanticLevel.ink(FurLevel.ERROR, dark)
}

// 玻璃色委托到 shared（本地保留同名函数保持向后兼容，调用方无需改 import）

@Composable fun glassSheetBg() = net.xinkong.furagent.shared.ui.glassSheetBg()
@Composable fun glassCardBg() = net.xinkong.furagent.shared.ui.glassCardBg()
@Composable fun glassCardBorder() = net.xinkong.furagent.shared.ui.glassCardBorder()
@Composable fun glassInputBg() = net.xinkong.furagent.shared.ui.glassInputBg()
@Composable fun glassInputBorder() = net.xinkong.furagent.shared.ui.glassInputBorder()
@Composable fun glassDivider() = net.xinkong.furagent.shared.ui.glassDivider()
@Composable fun glassFloatingBg() = net.xinkong.furagent.shared.ui.glassFloatingBg()
@Composable fun glassPageBg() = net.xinkong.furagent.shared.ui.glassPageBg()

// 玻璃高光
@Composable
fun GlassSheen(
    modifier: Modifier = Modifier,
    height: Dp = 80.dp,
    alpha: Float = 0.06f
) = net.xinkong.furagent.shared.ui.GlassSheen(modifier, height, alpha)

// 阴影颜色
@Composable
fun glassShadowColor() = net.xinkong.furagent.shared.ui.glassShadowColor()

// 全局背景（多 stop 径向渐变，不用 blur）
@Composable
fun GlassBackground(content: @Composable () -> Unit = {}) {
    val config = LocalConfiguration.current
    val screenW = config.screenWidthDp.dp
    val screenH = config.screenHeightDp.dp

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f

    val baseTop = if (isDark) Color(0xFF0B0F16) else Color(0xFFF8F9FC)
    val baseMid = if (isDark) Color(0xFF090C12) else Color(0xFFF3F5FA)
    val baseBottom = if (isDark) Color(0xFF06080D) else Color(0xFFEFF2F8)

    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary

    // 「简而美」：背景只用同色系双晕，不再叠紫色/薄荷色光斑。
    val a1 = if (isDark) 0.06f else 0.13f
    val a2 = if (isDark) 0.04f else 0.10f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to baseTop,
                    0.55f to baseMid,
                    1f to baseBottom
                )
            )
    ) {
        // 左上主色晕（5 段色标，自然衰减）
        Box(
            modifier = Modifier
                .size(screenW * 1.5f)
                .offset(x = -screenW * 0.55f, y = -screenH * 0.20f)
                .background(
                    Brush.radialGradient(
                        colorStops = arrayOf(
                            0.00f to primary.copy(alpha = a1),
                            0.22f to primary.copy(alpha = a1 * 0.62f),
                            0.45f to primary.copy(alpha = a1 * 0.28f),
                            0.72f to primary.copy(alpha = a1 * 0.08f),
                            1.00f to Color.Transparent
                        )
                    ),
                    shape = CircleShape
                )
        )
        // 右下 tertiary 晕
        Box(
            modifier = Modifier
                .size(screenW * 1.4f)
                .align(Alignment.BottomEnd)
                .offset(x = screenW * 0.45f, y = screenH * 0.25f)
                .background(
                    Brush.radialGradient(
                        colorStops = arrayOf(
                            0.00f to tertiary.copy(alpha = a2),
                            0.30f to tertiary.copy(alpha = a2 * 0.5f),
                            0.60f to tertiary.copy(alpha = a2 * 0.15f),
                            1.00f to Color.Transparent
                        )
                    ),
                    shape = CircleShape
                )
        )
        content()
    }
}

// 背景模糊
@Composable
fun ApplyBackgroundBlur(enabled: Boolean = true) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var foreground by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> foreground = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> foreground = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (!view.isInEditMode) {
        DisposableEffect(enabled, foreground) {
            val window = (view.context as? Activity)?.window
            val radius = if (enabled && foreground) 80 else 0
            try { window?.setBackgroundBlurRadius(radius) } catch (_: Exception) { }
            onDispose {
                try { window?.setBackgroundBlurRadius(0) } catch (_: Exception) { }
            }
        }
    }
}


// 页面模板 PocoPageTopBar

// 所有整屏 Page 的顶部标题栏统一走这一个实现：
//   - 标题：20sp Black + onBackground
//   - 副标题：11sp + onSurfaceVariant
//   - 返回按钮：ArrowBack + onBackground
//   - actions：可选（RowScope）
//   - 背景透明（透出 glassPageBg）

// 为什么收口 10+ 个 Page 各写一份几乎一样的 TopAppBar，改一处要动 10+ 个文件。
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PocoPageTopBar(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    /** 副标题颜色，默认 onSurfaceVariant。日志页副标题是 primary，需要覆盖。 */
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** 副标题可点击（如日志页点 Token 数看明细）。 */
    onSubtitleClick: (() -> Unit)? = null,
    /** 自定义副标题插槽（如状态圆点 + 文本），非 null 时优先于 subtitle 文本。 */
    subtitleContent: (@Composable () -> Unit)? = null
) {
    TopAppBar(
        // 全局 edge-to-edge 开启后，Material3 TopAppBar 不会自动给状态栏留白。
        // 各功能页 Scaffold 又统一设了 contentWindowInsets=0，导致顶栏标题钻到
        // 状态栏下面被遮挡。在这里统一补 padding，一处覆盖所有功能页。
        modifier = Modifier.statusBarsPadding(),
        title = {
            Column {
                Text(
                    title,
                    fontWeight = FontWeight.Black,
                    fontSize = 20.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(2.dp))
                if (subtitleContent != null) {
                    subtitleContent()
                } else {
                    Text(
                        subtitle,
                        fontSize = 11.sp,
                        color = subtitleColor,
                        modifier = if (onSubtitleClick != null) {
                            Modifier.clickable(onClick = onSubtitleClick)
                        } else Modifier
                    )
                }
            }
        },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = net.xinkong.furagent.shared.i18n.Localization.t("common.back"),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            titleContentColor = MaterialTheme.colorScheme.onBackground
        )
    )
}

// 标准卡片 PocoCard

// Android 端所有页面级卡片统一走这一个实现：
//   - 底色  glassCardBg()       (surfaceVariant 60% 半透明)
//   - 边框  0.5dp glassCardBorder()
//   - 圆角  24dp
//   - 阴影  3dp

// 禁止再手写 GlassShadow + Surface(color=..., shape=...)，
// 统一调用 PocoCard { ... }。若需特殊底色（警告/错误），
// 直接内层 Column 加背景色，或明确注释原因手写 Surface。

// 分组的折叠标题用 shared 的 FurSectionTitle，分割线用 FurDivider，
// 输入框用 PocoTextField，开关行用 PocoSwitchRow。

@Composable
fun PocoCard(
    modifier: Modifier = Modifier,
    /** true 时用 primary 描边，表示”选中/当前”状态。 */
    selectedBorder: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val shadowColor = glassShadowColor()
    val borderColor = if (selectedBorder) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
    } else glassCardBorder()
    val borderWidth = FurUi.BorderWidth
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = FurUi.CardElevation,
                shape = furContainerShape(),
                clip = false,
                ambientColor = shadowColor,
                spotColor = shadowColor
            )
    ) {
        Surface(
            color = glassCardBg(),
            shape = furContainerShape(),
            border = BorderStroke(borderWidth, borderColor),
            modifier = Modifier.fillMaxWidth()
        ) { Column(content = content) }
    }
}

// 标准弹窗 PocoAlertDialog

// 全项目 41 处 AlertDialog 都手写
//   shape = RoundedCornerShape(Radius.DIALOG),
//   containerColor = MaterialTheme.colorScheme.surface,
// 现统一走这个包装，只传业务参数。

@Composable
fun PocoAlertDialog(
    onDismiss: () -> Unit,
    title: String,
    text: @Composable (() -> Unit)? = null,
    confirmText: String = net.xinkong.furagent.shared.i18n.Localization.t("common.confirm"),
    confirmColor: Color = MaterialTheme.colorScheme.primary,
    onConfirm: () -> Unit,
    dismissText: String? = net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
    dismissColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onDismissClick: (() -> Unit)? = null,
    /** 可选的第三个按钮（放在 dismiss 左侧），用于「追加/覆盖」这类三选一场景。 */
    extraDismissText: String? = null,
    extraDismissColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onExtraDismissClick: (() -> Unit)? = null,
    titleContentColor: Color = MaterialTheme.colorScheme.onSurface,
    textContentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** 确定按钮是否可点（如输入框为空时置 false）。 */
    confirmEnabled: Boolean = true,
    /**
     * 是否允许点击弹窗外背景 / 按返回键关闭。
     *
     * 默认 false：确认类弹窗被误触关闭时，调用方常把 onDismiss 写成
     * 「resolve(false)」，AI 会直接收到「用户拒绝执行」。决定必须由按钮显式给出。
     * 纯查看类弹窗若确需保留旧行为，可显式传 true。
     */
    dismissOnClickOutside: Boolean = false,
    /**
     * true = 在主内容区打开一个常规编辑页（返回键可退出、内容可滚动、宽度不受弹窗限制）。
     * 带表单/编辑的弹窗应传 true；纯确认/查看类保持默认 false。
     * 与桌面端 GlassDialog(fullScreen=true) 对齐。
     */
    asPage: Boolean = false
) {
    if (asPage) {
        val currentDismiss by rememberUpdatedState(onDismiss)
        val close: () -> Unit = remember {
            { EditorPageBus.closeWith { currentDismiss() } }
        }
        val closeWith: ((() -> Unit) -> Unit) = remember {
            { action -> EditorPageBus.closeWith(action) }
        }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            EditorPageBus.open(
                EditorPageBus.Page(
                    title = title,
                    onClose = close,
                    content = { if (text != null) text() },
                    actions = {
                        // 复用原有按钮语义，避免各调用点重复实现确认/取消。
                        // 所有关闭路径都必须走 closeWith：否则 onConfirm 只把调用方的
                        // showXxx 置 false，bus 里残留页面永远不会被清，编辑页关不掉。
                        if (dismissText != null || extraDismissText != null) {
                            Row {
                                if (extraDismissText != null) {
                                    TextButton(onClick = { closeWith { onExtraDismissClick?.invoke() } }) {
                                        Text(extraDismissText, color = extraDismissColor)
                                    }
                                }
                                if (dismissText != null) {
                                    TextButton(onClick = {
                                        closeWith { onDismissClick?.invoke() ?: onDismiss() }
                                    }) {
                                        Text(dismissText, color = dismissColor)
                                    }
                                }
                            }
                        }
                        TextButton(onClick = { closeWith { onConfirm() } }, enabled = confirmEnabled) {
                            Text(
                                confirmText,
                                color = if (confirmEnabled) confirmColor
                                else confirmColor.copy(alpha = 0.38f),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                )
            )
        }
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnClickOutside = dismissOnClickOutside,
            dismissOnBackPress = dismissOnClickOutside
        ),
        shape = RoundedCornerShape(Radius.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        title = { Text(title) },
        text = text,
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                Text(
                    confirmText,
                    color = if (confirmEnabled) confirmColor
                    else confirmColor.copy(alpha = 0.38f),
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        dismissButton = if (dismissText != null || extraDismissText != null) {
            {
                Row {
                    if (extraDismissText != null) {
                        TextButton(onClick = { onExtraDismissClick?.invoke() }) {
                            Text(extraDismissText, color = extraDismissColor)
                        }
                    }
                    if (dismissText != null) {
                        TextButton(onClick = { onDismissClick?.invoke() ?: onDismiss() }) {
                            Text(dismissText, color = dismissColor)
                        }
                    }
                }
            }
        } else null
    )
}

/**
 * 统一的空状态组件。
 *
 * 全项目所有页面级空状态（无会话 / 无记忆 / 无定时任务 / 无 MCP / 无变量）统一走这里：
 * 具体尺寸与字阶由 shared.ui.FurEmptyState 统一定义（48dp 图标 / 15sp 标题 / 12sp 说明）。
 * 双端共用同一实现，避免手机与桌面空状态各自漂移。
 */
@Composable
fun PocoEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null
) {
    FurEmptyState(
        icon = icon,
        title = title,
        modifier = modifier,
        subtitle = subtitle,
        action = action
    )
}

/**
 * 统一的 OutlinedTextField 配色。
 *
 * 全项目所有 dialog / page 的输入框统一走这里：
 *   - 底色 surfaceVariant 50%
 *   - 主色描边走 primary，非主色描边 outlineVariant
 *
 * 为什么收口 30+ 处重复的 OutlinedTextFieldDefaults.colors(...) 分散在 5 个文件里，
 * 改一处配色要动 30 处。现在只有这一个来源。
 */
@Composable
fun pocoFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
)

@Composable
fun PocoTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String? = null,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingContent: @Composable (() -> Unit)? = null
) {
    Column {
        if (label != null) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp, start = 2.dp)
            )
        }
        OutlinedTextField(
            value = value, onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (minLines > 1) 88.dp else 0.dp),
            minLines = minLines, shape = RoundedCornerShape(Radius.SM),
            visualTransformation = visualTransformation,
            trailingIcon = trailingContent,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = glassInputBorder(),
                focusedContainerColor = glassInputBg(),
                unfocusedContainerColor = glassInputBg()
            )
        )
    }
}

/**
 * 统一的 Switch 配色。全项目所有 Switch 都走这里。
 *
 * 选中 = primary 轨道 + onPrimary 滑块
 * 未选 = surfaceVariant 轨道 + onSurfaceVariant 滑块 + outlineVariant 描边
 */
@Composable
fun pocoSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
    uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant
)

@Composable
fun PocoSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                maxLines = 1, softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = pocoSwitchColors()
        )
    }
}

