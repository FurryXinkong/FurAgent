package net.xinkong.furagent.data

import net.xinkong.furagent.shared.util.describe

import androidx.core.content.edit
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.ThinkingLevel
import org.json.JSONArray
import org.json.JSONObject

object SettingsStore {
    fun load(prefs: android.content.SharedPreferences): AppSettings {
        val profilesJson = prefs.getString(PrefKeys.MODEL_PROFILES, "") ?: ""
        val profiles: List<ModelProfile> = if (profilesJson.isBlank()) {
            defaultModelProfiles()
        } else {
            try {
                val arr = JSONArray(profilesJson)
                val list = mutableListOf<ModelProfile>()
                var skipped = 0
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                    if (o == null) { skipped++; continue }
                    // 逐条容错：单个模型配置坏了只跳过该条，不要整段回退默认值
                    // （用户配置了 10 个模型，其中一个缺字段就全丢是灾难）
                    try {
                        list.add(ModelProfileCodec.decode(o, i))
                    } catch (e: Exception) {
                        skipped++
                        AgentLogger.log(
                            "ERR",
                            "profiles[$i] 解析失败，已跳过：${e.describe}"
                        )
                    }
                }
                if (skipped > 0) {
                    AgentLogger.log("SYS", "已跳过 $skipped 个异常模型配置，保留 ${list.size} 个")
                }
                if (list.isEmpty()) defaultModelProfiles() else list
            } catch (e: Exception) {
                AgentLogger.log(
                    "ERR",
                    "解析模型配置失败，已回退到默认配置（可能丢失用户已配置的模型）：${e.describe}"
                )
                defaultModelProfiles()
            }
        }

        val currentId = prefs.getString(PrefKeys.CURRENT_PROFILE_ID, "")
            ?.takeIf { it.isNotBlank() }
            ?: profiles.firstOrNull()?.id ?: ""

        val disabled = StringSetCodec.decode(prefs.getString(PrefKeys.DISABLED_TOOLS, ""))

        val notifyTools = StringSetCodec.decode(prefs.getString(PrefKeys.NOTIFY_TOOLS, ""))

        val loaded = AppSettings(
            requireConfirmDelete = prefs.getBoolean(PrefKeys.CONFIRM_DELETE, true),
            requireConfirmWrite = prefs.getBoolean(PrefKeys.CONFIRM_WRITE, true),
            requireConfirmShell = prefs.getBoolean(PrefKeys.CONFIRM_SHELL, true),
            requireConfirmPython = prefs.getBoolean(PrefKeys.CONFIRM_PYTHON, true),
            requireConfirmUiAction = prefs.getBoolean(PrefKeys.CONFIRM_UI_ACTION, false),
            requireConfirmRemoteCall = if (prefs.contains(PrefKeys.CONFIRM_REMOTE_CALL))
                prefs.getBoolean(PrefKeys.CONFIRM_REMOTE_CALL, true) else true,
            enableMemory = prefs.getBoolean(PrefKeys.ENABLE_MEMORY, true),
            profiles = profiles,
            currentProfileId = currentId,
            customSystemPrompt = prefs.getString(PrefKeys.CUSTOM_SYSTEM, "") ?: "",
            disabledTools = disabled,
            thinkingLevel = if (prefs.contains("thinking_level"))
                ThinkingLevel.fromId(prefs.getString(PrefKeys.THINKING_LEVEL, null))
            else ThinkingLevel.fromLegacyBoolean(prefs.getBoolean(PrefKeys.ENABLE_THINKING, false)),
            expertPreset = prefs.getString(PrefKeys.EXPERT_PRESET, "general") ?: "general",
            autoSpeakReplies = prefs.getBoolean(PrefKeys.AUTO_SPEAK_REPLIES, false),
            notifyFinalReply = prefs.getBoolean(PrefKeys.NOTIFY_FINAL_REPLY, false),
            // 去掉硬编码上限 用户设多少就多少，只保证 >= 1
            maxToolCallLoops = prefs.getInt(PrefKeys.MAX_TOOL_CALL_LOOPS, 20).coerceAtLeast(1),
        contextTokenBudgetK = prefs.getInt(PrefKeys.CONTEXT_TOKEN_BUDGET_K, 100).coerceIn(0, 2000),
            compactRatioPercent = prefs.getInt(PrefKeys.COMPACT_RATIO_PERCENT, 85).coerceIn(50, 95),
            notificationMode = prefs.getString(PrefKeys.NOTIFICATION_MODE, "off") ?: "off",
            notifyTools = notifyTools,
            imageCompress = prefs.getBoolean(PrefKeys.IMAGE_COMPRESS, true),
            imageCompressQuality = prefs.getInt(PrefKeys.IMAGE_COMPRESS_QUALITY, 70).coerceIn(30, 100),
            imageCompressMaxDim = prefs.getInt(PrefKeys.IMAGE_COMPRESS_MAX_DIM, 1280).coerceIn(320, 4096),
            pcBridgeEnabled = prefs.getBoolean(PrefKeys.PC_BRIDGE_ENABLED, false),
            pcBridgeHost = prefs.getString(PrefKeys.PC_BRIDGE_HOST, "") ?: "",
            pcBridgePort = prefs.getInt(PrefKeys.PC_BRIDGE_PORT, 8425).coerceIn(1, 65535),
            pcBridgeToken = prefs.getString(PrefKeys.PC_BRIDGE_TOKEN, "") ?: "",
            pcReceiveDir = run {
                val raw = prefs.getString(PrefKeys.PC_RECEIVE_DIR, "/sdcard/FurAgent/downloads")
                    ?.takeIf { it.isNotBlank() } ?: "/sdcard/FurAgent/downloads"
                // 一次性迁移 2026-10-19 历史默认值 /sdcard/FurAgent/received 是写错的，
                // 读到旧值时自动改成 downloads/ 并写回 prefs，避免每次启动重复判断。
                // 不迁移目录内容：旧 received/ 里已有的文件由用户自行处理。
                if (raw == "/sdcard/FurAgent/received") {
                    val migrated = "/sdcard/FurAgent/downloads"
                    try {
                        prefs.edit().putString(PrefKeys.PC_RECEIVE_DIR, migrated).apply()
                    } catch (_: Exception) { }
                    AgentLogger.log("SYS", "receiveDir 迁移：received → downloads")
                    migrated
                } else raw
            },
            imageProfileId = prefs.getString(PrefKeys.IMAGE_PROFILE_ID, "") ?: "",
            summaryProfileId = prefs.getString(PrefKeys.SUMMARY_PROFILE_ID, "") ?: "",
            compactProfileId = prefs.getString(PrefKeys.COMPACT_PROFILE_ID, "") ?: "",
            subAgentProfileId = prefs.getString(PrefKeys.SUB_AGENT_PROFILE_ID, "") ?: "",
            languageMode = prefs.getString(PrefKeys.LANGUAGE_MODE, "system") ?: "system",
            showTokenBar = prefs.getBoolean(PrefKeys.SHOW_TOKEN_BAR, false),
            showModifiedFiles = prefs.getBoolean(PrefKeys.SHOW_MODIFIED_FILES, false),
            enableNewSessionSuggest = prefs.getBoolean(PrefKeys.ENABLE_NEW_SESSION_SUGGEST, false),
            fileBackupEnabled = prefs.getBoolean(PrefKeys.FILE_BACKUP_ENABLED, true),
            // 隐藏的设置分组：用 | 分隔（与 disabledTools 一致）
            hiddenSettings = StringSetCodec.decode(prefs.getString(PrefKeys.HIDDEN_SETTINGS, ""))
        )
        // 加载即同步界面语言，保证冷启动读到持久化选择（setLanguageMode 内部 preload + 更新 Compose state）
        net.xinkong.furagent.shared.i18n.Localization.setLanguageMode(
            net.xinkong.furagent.shared.i18n.Localization.LanguageMode.from(loaded.languageMode)
        )
        return loaded
    }

    fun save(prefs: android.content.SharedPreferences, s: AppSettings) {
        val arr = JSONArray()
        s.profiles.forEach {
            arr.put(ModelProfileCodec.encode(it))
        }
        prefs.edit {
            putBoolean("confirm_delete", s.requireConfirmDelete)
                .putBoolean(PrefKeys.CONFIRM_WRITE, s.requireConfirmWrite)
                .putBoolean(PrefKeys.CONFIRM_SHELL, s.requireConfirmShell)
                .putBoolean(PrefKeys.CONFIRM_PYTHON, s.requireConfirmPython)
                .putBoolean(PrefKeys.CONFIRM_UI_ACTION, s.requireConfirmUiAction)
                .putBoolean(PrefKeys.CONFIRM_REMOTE_CALL, s.requireConfirmRemoteCall)
                .putBoolean(PrefKeys.ENABLE_MEMORY, s.enableMemory)
                .putString(PrefKeys.MODEL_PROFILES, arr.toString())
                .putString(PrefKeys.CURRENT_PROFILE_ID, s.currentProfileId)
                .putString(PrefKeys.CUSTOM_SYSTEM, s.customSystemPrompt)
                .putString(PrefKeys.DISABLED_TOOLS, StringSetCodec.encode(s.disabledTools))
                .putString(PrefKeys.THINKING_LEVEL, s.thinkingLevel.id)
                .putString(PrefKeys.EXPERT_PRESET, s.expertPreset)
                .putBoolean(PrefKeys.AUTO_SPEAK_REPLIES, s.autoSpeakReplies)
                .putBoolean(PrefKeys.NOTIFY_FINAL_REPLY, s.notifyFinalReply)
                .putInt(PrefKeys.MAX_TOOL_CALL_LOOPS, s.maxToolCallLoops.coerceAtLeast(1))
            .putInt(PrefKeys.CONTEXT_TOKEN_BUDGET_K, s.contextTokenBudgetK.coerceIn(0, 2000))
                .putInt(PrefKeys.COMPACT_RATIO_PERCENT, s.compactRatioPercent.coerceIn(50, 95))
                .putString(PrefKeys.NOTIFICATION_MODE, s.notificationMode)
                .putString(PrefKeys.NOTIFY_TOOLS, StringSetCodec.encode(s.notifyTools))
                .putBoolean(PrefKeys.IMAGE_COMPRESS, s.imageCompress)
                .putInt(PrefKeys.IMAGE_COMPRESS_QUALITY, s.imageCompressQuality.coerceIn(30, 100))
                .putInt(PrefKeys.IMAGE_COMPRESS_MAX_DIM, s.imageCompressMaxDim.coerceIn(320, 4096))
                .putBoolean(PrefKeys.PC_BRIDGE_ENABLED, s.pcBridgeEnabled)
                .putString(PrefKeys.PC_BRIDGE_HOST, s.pcBridgeHost)
                .putInt(PrefKeys.PC_BRIDGE_PORT, s.pcBridgePort.coerceIn(1, 65535))
                .putString(PrefKeys.PC_BRIDGE_TOKEN, s.pcBridgeToken)
                .putString(PrefKeys.PC_RECEIVE_DIR, s.pcReceiveDir)
                .putString(PrefKeys.IMAGE_PROFILE_ID, s.imageProfileId)
                .putString(PrefKeys.SUMMARY_PROFILE_ID, s.summaryProfileId)
                .putString(PrefKeys.COMPACT_PROFILE_ID, s.compactProfileId)
                .putString(PrefKeys.SUB_AGENT_PROFILE_ID, s.subAgentProfileId)
                .putString(PrefKeys.LANGUAGE_MODE, s.languageMode)
                .putBoolean(PrefKeys.SHOW_TOKEN_BAR, s.showTokenBar)
                .putBoolean(PrefKeys.SHOW_MODIFIED_FILES, s.showModifiedFiles)
                .putBoolean(PrefKeys.ENABLE_NEW_SESSION_SUGGEST, s.enableNewSessionSuggest)
                .putBoolean(PrefKeys.FILE_BACKUP_ENABLED, s.fileBackupEnabled)
                .putString(PrefKeys.HIDDEN_SETTINGS, StringSetCodec.encode(s.hiddenSettings))
        }
    }
}