package net.xinkong.furagent.shared.i18n

/**
 * 系统语言检测（各平台实现）。
 * 返回 BCP-47 语言标签，如 "zh-CN" / "en-US"，由 [Localization] 归一化。
 */
expect fun detectSystemLanguageTag(): String
