package net.xinkong.furagent.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import net.xinkong.furagent.desktop.ui.theme.Radius
import net.xinkong.furagent.shared.icons.Icons

/**
 * 桌面端功能导览（一页，可跳过）。
 *
 * 只讲"哪个功能在哪里"，不讲功能本身怎么用。
 * 用户第一次启动桌面端时弹出，看过一次就不再弹。
 */
@Composable
fun OnboardingGuideDialog(onFinished: () -> Unit) {
    Dialog(
        onDismissRequest = onFinished,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                color = CardColor(),
                shape = RoundedCornerShape(Radius.LG),
                border = BorderStroke(1.dp, BorderColor()),
                shadowElevation = 20.dp,
                modifier = Modifier
                    .widthIn(min = 480.dp, max = 560.dp)
                    .padding(24.dp)
            ) {
                Column(
                    Modifier
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.welcome_to_furagent"),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Black,
                        color = TextPrimary()
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.this_shows_where_each_feature_is_on_desktop_one_look_and_you"),
                        fontSize = 12.sp,
                        color = TextSecondary()
                    )
                    Spacer(Modifier.height(20.dp))

                    GuideItem(
                        Icons.AutoMirrored.Filled.ViewSidebar,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.the_left_side_holds_all_page_entries_long_term_memory_schedu")
                    )
                    GuideItem(
                        Icons.Default.Forum,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.conversation_history_3"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.middle_of_the_sidebar_right_click_any_conversation_to_rename")
                    )
                    GuideItem(
                        Icons.Default.Code,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.custom_scripts_skill"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_custom_scripts_put_python_scripts_in_furagent_script")
                    )
                    GuideItem(
                        Icons.Default.Extension,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.mcp_server"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_mcp_connect_third_party_tools_filesystem_database_br")
                    )
                    GuideItem(
                        Icons.Default.PictureInPicture,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.desktop_overlay"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.settings_appearance_desktop_floating_window_a_separate_alway")
                    )
                    GuideItem(
                        Icons.Default.Terminal,
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.logs_status"),
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.sidebar_logs_status_panel_logs_are_kept_per_day_for_7_days_t")
                    )

                    Spacer(Modifier.height(20.dp))

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        PrimaryButton(text = net.xinkong.furagent.shared.i18n.Localization.t("ui.get_started"), onClick = onFinished)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideItem(icon: ImageVector, title: String, desc: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(Radius.XS))
                .background(CardStrongColor()),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = AccentColor(),
                modifier = Modifier.size(16.dp)
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.fillMaxWidth()) {
            Text(
                title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = TextPrimary()
            )
            Spacer(Modifier.height(3.dp))
            Text(
                desc,
                fontSize = 11.sp,
                color = TextSecondary(),
                lineHeight = 17.sp
            )
        }
    }
}