package net.xinkong.furagent.shared.memory

import net.xinkong.furagent.shared.i18n.Localization

/**
 * System Prompt 变量渲染器（双端共用）。
 *
 * 背景：过去两端各自写散落的 `.replace("{TIME}", ...)` 链，
 * 手机支持 {TIME}/{PATHS}，桌面支持 {TIME}/{OS}，变量集合不一致、易漏。
 * 这里统一渲染所有变量，并新增语言相关变量——按系统语言输出中文/英文，未匹配回退中文，
 * 与 i18n 引擎 [Localization] 同一套语言判定。
 *
 * 支持的变量（大小写敏感，未提供的变量原样保留，便于用户自定义模板留占位）：
 *   {TIME}                 当前日期
 *   {OS}                   操作系统信息（桌面端提供；手机端可给 "Android"）
 *   {PATHS}                文件路径说明
 *   {LANGUAGE}             当前语言名（中文 / English）
 *   {LANGUAGE_INSTRUCTION} 回答语言指令（"请用中文回答用户。" / "Please respond ... English."）
 *   {APP_NAME}             应用名
 *
 * 用法：
 * ```
 * PromptVariables.render(template) {
 *     time(now); os(os); paths("设备上的文件")
 * }
 * ```
 */
object PromptVariables {

    class Builder {
        private val values = LinkedHashMap<String, String>()

        fun time(v: String) = apply { values["TIME"] = v }
        fun os(v: String) = apply { values["OS"] = v }
        fun paths(v: String) = apply { values["PATHS"] = v }
        fun appName(v: String) = apply { values["APP_NAME"] = v }

        /** 注入语言相关变量（按系统语言，未匹配回退中文）。 */
        fun language() = apply {
            values["LANGUAGE"] = Localization.t("prompt.language_name")
            values["LANGUAGE_INSTRUCTION"] = Localization.t("prompt.language_instruction")
        }

        fun put(key: String, value: String) = apply { values[key] = value }

        fun render(template: String): String {
            var out = template
            values.forEach { (k, v) -> out = out.replace("{$k}", v) }
            return out
        }
    }

    fun render(template: String, block: Builder.() -> Unit): String =
        Builder().apply(block).render(template)

    /** 单独取回答语言指令（供不使用完整渲染器的调用点追加到 prompt 末尾）。 */
    fun languageInstruction(): String = Localization.t("prompt.language_instruction")
}
