package net.xinkong.furagent.data

/**
 * SharedPreferences 键名（唯一真相源）。
 *
 * SettingsStore / SettingsTools / 各页面必须共用，避免读写两端键名漂移。
 * 注意：字符串值保持原样，确保已有用户配置不丢失。
 */
object PrefKeys {
    const val AUTO_SPEAK_REPLIES = "auto_speak_replies"
    const val COMPACT_PROFILE_ID = "compact_profile_id"
    const val CONFIRM_DELETE = "confirm_delete"
    const val CONFIRM_PYTHON = "confirm_python"
    const val CONFIRM_REMOTE_CALL = "confirm_remote_call"
    const val CONFIRM_SHELL = "confirm_shell"
    const val CONFIRM_UI_ACTION = "confirm_ui_action"
    const val CONFIRM_WRITE = "confirm_write"
    const val CONTEXT_TOKEN_BUDGET_K = "context_token_budget_k"
    const val COMPACT_RATIO_PERCENT = "compact_ratio_percent"
    const val CURRENT_PROFILE_ID = "current_profile_id"
    const val CUSTOM_SYSTEM = "custom_system"
    const val DISABLED_TOOLS = "disabled_tools"
    const val ENABLE_MEMORY = "enable_memory"
    const val ENABLE_NEW_SESSION_SUGGEST = "enable_new_session_suggest"
    const val ENABLE_THINKING = "enable_thinking"
    const val EXPERT_PRESET = "expert_preset"
    const val FILE_BACKUP_ENABLED = "file_backup_enabled"
    const val HIDDEN_SETTINGS = "hidden_settings"
    const val IMAGE_COMPRESS = "image_compress"
    const val IMAGE_COMPRESS_MAX_DIM = "image_compress_max_dim"
    const val IMAGE_COMPRESS_QUALITY = "image_compress_quality"
    const val IMAGE_PROFILE_ID = "image_profile_id"
    const val LANGUAGE_MODE = "language_mode"
    const val MAX_TOOL_CALL_LOOPS = "max_tool_call_loops"
    const val MODEL_PROFILES = "model_profiles"
    const val NOTIFICATION_MODE = "notification_mode"
    const val NOTIFY_FINAL_REPLY = "notify_final_reply"
    const val NOTIFY_TOOLS = "notify_tools"
    const val PC_BRIDGE_ENABLED = "pc_bridge_enabled"
    const val PC_BRIDGE_HOST = "pc_bridge_host"
    const val PC_BRIDGE_PORT = "pc_bridge_port"
    const val PC_BRIDGE_TOKEN = "pc_bridge_token"
    const val PC_RECEIVE_DIR = "pc_receive_dir"
    const val SHOW_MODIFIED_FILES = "show_modified_files"
    const val SHOW_TOKEN_BAR = "show_token_bar"
    const val SUB_AGENT_PROFILE_ID = "sub_agent_profile_id"
    const val SUMMARY_PROFILE_ID = "summary_profile_id"
    const val THINKING_LEVEL = "thinking_level"
}