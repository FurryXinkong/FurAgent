package net.xinkong.furagent.ui.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.bridge.AndroidSyncBridge
import net.xinkong.furagent.bridge.PcBridgeClient
import net.xinkong.furagent.data.SyncSettings
import net.xinkong.furagent.ui.PocoCard
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 电脑互联 - 数据同步 Tab。
 *
 * 去中心化 LWW：手机和电脑互为服务器，断网各用本地，重连按"谁改得晚谁为准"合并。
 * 这里提供手动触发和自动同步开关，覆盖 AI 口头指令之外的兜底入口。
 */
@Composable
fun PcSyncTab(
    modifier: Modifier = Modifier,
    connected: Boolean,
    onInfo: (String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var busy by remember { mutableStateOf("") }
    var report by remember { mutableStateOf("") }
    val scroll = rememberScrollState()

    var autoSync by remember {
        mutableStateOf(SyncSettings.autoSyncOnConnect.also { SyncSettings.init(context) })
    }

    LaunchedEffect(Unit) { SyncSettings.init(context); autoSync = SyncSettings.autoSyncOnConnect }

    fun run(action: String) {
        if (!connected && action != "status_local") {
            onInfo(net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_not_connected_2")); return
        }
        busy = action
        report = ""
        kotlinx.coroutines.GlobalScope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    PcBridgeClient.ensureHttpInfo()
                    val base = PcBridgeClient.getBaseUrl()
                    val token = java.net.URLEncoder.encode(PcBridgeClient.getHttpToken(), "UTF-8")
                    when (action) {
                        "status" -> {
                            val localFp = AndroidSyncBridge.fingerprint(context)
                            val remoteFp = httpGet("$base/sync_fingerprint?token=$token")
                            when {
                                remoteFp == null -> net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_could_not_read_the_pc_fingerprint_not_connected_or_ch")
                                localFp == remoteFp -> net.xinkong.furagent.shared.i18n.Localization.t("ui.both_sides_are_in_sync")
                                else -> "两端数据有差异。\n本机：${localFp.take(90)}\n电脑：${remoteFp.take(90)}"
                            }
                        }
                        "push" -> {
                            val body = AndroidSyncBridge.export(context)
                            val resp = httpPost("$base/sync_push?token=$token&confirm=true", body)
                            if (resp == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_could_not_push_to_the_pc") else "手机→电脑同步完成：$resp"
                        }
                        "pull" -> {
                            val body = httpGet("$base/sync_pull?token=$token&device=pc")
                            if (body == null) net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_could_not_pull_data_from_the_pc")
                            else "电脑→手机同步完成：\n${AndroidSyncBridge.apply(context, body, false).render()}"
                        }
                        "both" -> {
                            val pushBody = AndroidSyncBridge.export(context)
                            val pushResp = httpPost("$base/sync_push?token=$token&confirm=true", pushBody)
                                ?: return@withContext net.xinkong.furagent.shared.i18n.Localization.t("ui.failed_push_phase_failed")
                            val pullBody = httpGet("$base/sync_pull?token=$token&device=pc")
                                ?: return@withContext "推送成功但拉取失败：$pushResp"
                            val rep = AndroidSyncBridge.apply(context, pullBody, false)
                            "双向同步完成。\n推送：$pushResp\n拉取：${rep.render()}"
                        }
                        else -> net.xinkong.furagent.shared.i18n.Localization.t("ui.unknown_operation")
                    }
                } catch (e: Exception) {
                    "失败：${e.javaClass.simpleName}: ${e.message}"
                }
            }
            report = r
            busy = ""
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        PocoCard {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.two_device_data_sync"), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                net.xinkong.furagent.shared.i18n.Localization.t("ui.phone_and_pc_act_as_servers_for_each_other_offline_each_uses") +
                        net.xinkong.furagent.shared.i18n.Localization.t("ui.syncs_conversations_memories_knowledge_base_scripts_diary_an"),
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_sync_on_connect"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                Switch(
                    checked = autoSync,
                    onCheckedChange = {
                        autoSync = it
                        SyncSettings.setAutoSyncOnConnect(context, it)
                        onInfo(if (it) net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_sync_enabled") else net.xinkong.furagent.shared.i18n.Localization.t("ui.auto_sync_disabled"))
                    }
                )
            }
        }

        if (!connected) {
            PocoCard {
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_not_connected_2"), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.manual_sync_requires_a_pc_connection_offline_both_devices_wo"),
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        PocoCard {
            Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.manual_sync"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { run("status") }, enabled = connected && busy.isEmpty(), modifier = Modifier.weight(1f)) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.compare"), fontSize = 12.sp)
                }
                Button(onClick = { run("both") }, enabled = connected && busy.isEmpty(), modifier = Modifier.weight(1f)) {
                    Text(if (busy == "both") net.xinkong.furagent.shared.i18n.Localization.t("ui.syncing") else net.xinkong.furagent.shared.i18n.Localization.t("ui.two_way_sync"), fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { run("push") }, enabled = connected && busy.isEmpty(), modifier = Modifier.weight(1f)) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.phone_pc"), fontSize = 11.sp)
                }
                OutlinedButton(onClick = { run("pull") }, enabled = connected && busy.isEmpty(), modifier = Modifier.weight(1f)) {
                    Text(net.xinkong.furagent.shared.i18n.Localization.t("ui.pc_phone"), fontSize = 11.sp)
                }
            }
        }

        if (report.isNotBlank()) {
            PocoCard {
                SelectionContainer {
                    Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

private fun httpGet(url: String): String? = try {
    okhttp3.OkHttpClient.Builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
        .newCall(okhttp3.Request.Builder().url(url).get().build()).execute().use {
            if (it.isSuccessful) it.body.string() else null
        }
} catch (_: Exception) { null }

private fun httpPost(url: String, body: String): String? = try {
    val reqBody = body.toRequestBody("application/json; charset=utf-8".toMediaType())
    okhttp3.OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
        .build()
        .newCall(okhttp3.Request.Builder().url(url).post(reqBody).build()).execute().use {
            if (it.isSuccessful) it.body.string() else null
        }
} catch (_: Exception) { null }
