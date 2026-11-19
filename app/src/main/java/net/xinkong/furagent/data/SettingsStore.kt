package net.xinkong.furagent.data

import androidx.core.content.edit
import net.xinkong.furagent.core.AgentLogger
import net.xinkong.furagent.shared.ThinkingLevel
import org.json.JSONArray
import org.json.JSONObject

object SettingsStore {
    fun load(prefs: android.content.SharedPreferences): AppSettings {
        val profilesJson = prefs.getString("model_profiles", "") ?: ""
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
                        list.add(
                            ModelProfile(
                                id = o.optString("id", "profile_$i"),
                                name = o.optString("name", "模型 $i"),
                                apiKey = o.optString("apiKey", ""),
                                baseUrl = o.optString("baseUrl", ""),
                                model = o.optString("model", ""),
                                isBuiltIn = o.optBoolean("isBuiltIn", false),
                                supportsDisableThinking = o.optBoolean("supportsDisableThinking", true),
                                supportsThinking = o.optBoolean("supportsThinking", true),
                                supportsVision = o.optBoolean("supportsVision", true),
                                temperature = o.optDouble("temperature", 0.1),
                                kind = o.optString("kind", "chat").ifBlank { "chat" },
                                protocol = o.optString("protocol", "openai").ifBlank { "openai" }
                            )
                        )
                    } catch (e: Exception) {
                        skipped++
                        AgentLogger.log(
                            "ERR",
                            "profiles[$i] 解析失败，已跳过：${e.javaClass.simpleName}: ${e.message}"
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
                    "解析模型配置失败，已回退到默认配置（可能丢失用户已配置的模型）：${e.javaClass.simpleName}: ${e.message}"
                )
                defaultModelProfiles()
            }
        }

        val currentId = prefs.getString("current_profile_id", "")
            ?.takeIf { it.isNotBlank() }
            ?: profiles.firstOrNull()?.id ?: ""

        val disabled = prefs.getString("disabled_tools", "")
            ?.split("|")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

        val notifyTools = prefs.getString("notify_tools", "")
            ?.split("|")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

        val loaded = AppSettings(
            requireConfirmDelete = prefs.getBoolean("confirm_delete", true),
            requireConfirmWrite = prefs.getBoolean("confirm_write", true),
            requireConfirmShell = prefs.getBoolean("confirm_shell", true),
            requireConfirmPython = prefs.getBoolean("confirm_python", true),
            requireConfirmUiAction = prefs.getBoolean("confirm_ui_action", false),
            requireConfirmRemoteCall = prefs.getBoolean("confirm_remote_call", false),
            exportIncludeToolCalls = prefs.getBoolean("export_include_tool_calls", true),
            enableMemory = prefs.getBoolean("enable_memory", true),
            profiles = profiles,
            currentProfileId = currentId,
            customSystemPrompt = prefs.getString("custom_system", "") ?: "",
            disabledTools = disabled,
            thinkingLevel = if (prefs.contains("thinking_level"))
                ThinkingLevel.fromId(prefs.getString("thinking_level", null))
            else ThinkingLevel.fromLegacyBoolean(prefs.getBoolean("enable_thinking", false)),
            workMode = prefs.getString("work_mode", "auto") ?: "auto",
            expertPreset = prefs.getString("expert_preset", "general") ?: "general",
            autoSpeakReplies = prefs.getBoolean("auto_speak_replies", false),
            // 去掉硬编码上限 用户设多少就多少，只保证 >= 1
            maxToolCallLoops = prefs.getInt("max_tool_call_loops", 20).coerceAtLeast(1),
        contextTokenBudgetK = prefs.getInt("context_token_budget_k", 100).coerceIn(0, 2000),
            notificationMode = prefs.getString("notification_mode", "off") ?: "off",
            notifyTools = notifyTools,
            imageCompress = prefs.getBoolean("image_compress", true),
            imageCompressQuality = prefs.getInt("image_compress_quality", 70).coerceIn(30, 100),
            imageCompressMaxDim = prefs.getInt("image_compress_max_dim", 1280).coerceIn(320, 4096),
            pcBridgeEnabled = prefs.getBoolean("pc_bridge_enabled", false),
            pcBridgeHost = prefs.getString("pc_bridge_host", "") ?: "",
            pcBridgePort = prefs.getInt("pc_bridge_port", 8425).coerceIn(1, 65535),
            pcReceiveDir = run {
                val raw = prefs.getString("pc_receive_dir", "/sdcard/FurAgent/downloads")
                    ?.takeIf { it.isNotBlank() } ?: "/sdcard/FurAgent/downloads"
                // 一次性迁移 2026-10-19 历史默认值 /sdcard/FurAgent/received 是写错的，
                // 读到旧值时自动改成 downloads/ 并写回 prefs，避免每次启动重复判断。
                // 不迁移目录内容：旧 received/ 里已有的文件由用户自行处理。
                if (raw == "/sdcard/FurAgent/received") {
                    val migrated = "/sdcard/FurAgent/downloads"
                    try {
                        prefs.edit().putString("pc_receive_dir", migrated).apply()
                    } catch (_: Exception) { }
                    AgentLogger.log("SYS", "receiveDir 迁移：received → downloads")
                    migrated
                } else raw
            },
            imageProfileId = prefs.getString("image_profile_id", "") ?: "",
            summaryProfileId = prefs.getString("summary_profile_id", "") ?: "",
            compactProfileId = prefs.getString("compact_profile_id", "") ?: "",
            subAgentProfileId = prefs.getString("sub_agent_profile_id", "") ?: "",
            languageMode = prefs.getString("language_mode", "system") ?: "system",
            showTokenBar = prefs.getBoolean("show_token_bar", false),
            showModifiedFiles = prefs.getBoolean("show_modified_files", false),
            enableNewSessionSuggest = prefs.getBoolean("enable_new_session_suggest", false),
            fileBackupEnabled = prefs.getBoolean("file_backup_enabled", true),
            // 隐藏的设置分组：用 | 分隔（与 disabledTools 一致）
            hiddenSettings = prefs.getString("hidden_settings", "")
                ?.split("|")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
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
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("name", it.name)
                put("apiKey", it.apiKey)
                put("baseUrl", it.baseUrl)
                put("model", it.model)
                put("isBuiltIn", it.isBuiltIn)
                put("supportsDisableThinking", it.supportsDisableThinking)
                put("supportsThinking", it.supportsThinking)
                put("supportsVision", it.supportsVision)
                put("temperature", it.temperature)
                put("kind", it.kind)
                put("protocol", it.protocol)
            })
        }
        prefs.edit {
            putBoolean("confirm_delete", s.requireConfirmDelete)
                .putBoolean("confirm_write", s.requireConfirmWrite)
                .putBoolean("confirm_shell", s.requireConfirmShell)
                .putBoolean("confirm_python", s.requireConfirmPython)
                .putBoolean("confirm_ui_action", s.requireConfirmUiAction)
                .putBoolean("confirm_remote_call", s.requireConfirmRemoteCall)
                .putBoolean("export_include_tool_calls", s.exportIncludeToolCalls)
                .putBoolean("enable_memory", s.enableMemory)
                .putString("model_profiles", arr.toString())
                .putString("current_profile_id", s.currentProfileId)
                .putString("custom_system", s.customSystemPrompt)
                .putString("disabled_tools", s.disabledTools.joinToString("|"))
                .putString("thinking_level", s.thinkingLevel.id)
                .putString("work_mode", s.workMode)
                .putString("expert_preset", s.expertPreset)
                .putBoolean("auto_speak_replies", s.autoSpeakReplies)
                .putInt("max_tool_call_loops", s.maxToolCallLoops.coerceAtLeast(1))
            .putInt("context_token_budget_k", s.contextTokenBudgetK.coerceIn(0, 2000))
                .putString("notification_mode", s.notificationMode)
                .putString("notify_tools", s.notifyTools.joinToString("|"))
                .putBoolean("image_compress", s.imageCompress)
                .putInt("image_compress_quality", s.imageCompressQuality.coerceIn(30, 100))
                .putInt("image_compress_max_dim", s.imageCompressMaxDim.coerceIn(320, 4096))
                .putBoolean("pc_bridge_enabled", s.pcBridgeEnabled)
                .putString("pc_bridge_host", s.pcBridgeHost)
                .putInt("pc_bridge_port", s.pcBridgePort.coerceIn(1, 65535))
                .putString("pc_receive_dir", s.pcReceiveDir)
                .putString("image_profile_id", s.imageProfileId)
                .putString("summary_profile_id", s.summaryProfileId)
                .putString("compact_profile_id", s.compactProfileId)
                .putString("sub_agent_profile_id", s.subAgentProfileId)
                .putString("language_mode", s.languageMode)
                .putBoolean("show_token_bar", s.showTokenBar)
                .putBoolean("show_modified_files", s.showModifiedFiles)
                .putBoolean("enable_new_session_suggest", s.enableNewSessionSuggest)
                .putBoolean("file_backup_enabled", s.fileBackupEnabled)
                .putString("hidden_settings", s.hiddenSettings.joinToString("|"))
        }
    }
}